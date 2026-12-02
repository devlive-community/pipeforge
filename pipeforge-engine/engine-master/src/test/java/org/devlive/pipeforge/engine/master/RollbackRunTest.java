/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.master;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.core.plan.JobPlan;
import org.devlive.pipeforge.engine.api.RollbackResult;
import org.devlive.pipeforge.engine.api.SubmitOptions;
import org.devlive.pipeforge.engine.master.RunStates.State;
import org.devlive.pipeforge.engine.rpc.InProcessRpc;
import org.devlive.pipeforge.engine.rpc.JobMasterGateway;
import org.devlive.pipeforge.engine.rpc.TaskExecutorGateway;
import org.devlive.pipeforge.engine.testing.Probe;
import org.devlive.pipeforge.engine.testing.TestConnectors;
import org.devlive.pipeforge.engine.worker.TaskExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Rollbacks of failed runs (failure handling design, section 4.5): prepared before the tasks,
 * finalized on success, rolled back by the job master after a failure, a timeout or a cancel with
 * rollback, by request for runs the server retries, again after a rollback that failed, and before
 * an attempt that starts over.
 */
class RollbackRunTest {

    final JobMasters jobs = new JobMasters();
    final InProcessRpc.Endpoint<JobMasterGateway> master = InProcessRpc.serve("master", jobs);
    final TaskExecutor executor = new TaskExecutor("local", master.gateway(), null, null, null);
    final InProcessRpc.Endpoint<TaskExecutorGateway> worker = InProcessRpc.serve("worker", executor);
    final ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor();
    final Map<String, Supplier<JobPlan>> definitions = new ConcurrentHashMap<>();
    final Dispatcher dispatcher = new Dispatcher(
            submission -> new Dispatcher.Planned(
                    definitions.get(submission.definition()).get(), () -> {}),
            plan -> Placement.local(worker.gateway()),
            jobs,
            SubmitOptions.defaults(),
            timers,
            Clock.systemUTC(),
            100);

    @AfterEach
    void stop() {
        dispatcher.close();
        executor.close();
        worker.close();
        master.close();
        timers.shutdownNow();
    }

    static Dispatcher.Submission submission(String run, String definition, int attempt, boolean byRequest) {
        return new Dispatcher.Submission(
                "job-1", run, definition, Map.of(), null, Map.of(), null, null, attempt, byRequest);
    }

    Dispatcher.RunStatus awaitEnd(String run) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (true) {
            Dispatcher.RunStatus status = dispatcher.status(run);
            if (status.state().isTerminal() && dispatcher.result(run).isPresent()) {
                return status;
            }
            assertThat(System.nanoTime()).as("run %s ends", run).isLessThan(deadline);
            Thread.sleep(5);
        }
    }

    /** A job whose sink rolls back, with {@code source} and {@code sink} options. */
    String job(String name, String source, String sink, String env) {
        String probe = Probe.create();
        definitions.put(name, () -> TestConnectors.job(probe, source, null, "on-failure: rollback" + sink, 1, env));
        return probe;
    }

    static List<State> states(Dispatcher.RunStatus status) {
        return status.transitions().stream().map(RunStates.Transition::to).toList();
    }

    @Test
    void preparesAndFinalizesARunThatSucceeds() throws Exception {
        String probe = job("ok", "rows: 20, splits: 2", "", "");
        dispatcher.submit(submission("run-1", "ok", 1, false));
        Dispatcher.RunStatus end = awaitEnd("run-1");
        assertThat(end.state()).isEqualTo(State.SUCCESS);
        assertThat(end.rollback()).isNull();
        assertThat(Probe.get(probe).rollbackCalls).containsExactly("prepare run-1", "finalize run-1");
        assertThat(Probe.get(probe).writerRollbackModes)
                .as("the writers know the strategy and the run")
                .containsExactly("STAGING_SWAP run-1");
        assertThat(Probe.get(probe).rows).hasSize(20);
    }

    @Test
    void rollsBackARunThatFailedAndEndsItFailed() throws Exception {
        String probe = job("fails", "rows: 20, splits: 2", ", fail-at: 5", "");
        dispatcher.submit(submission("run-1", "fails", 1, false));
        Dispatcher.RunStatus end = awaitEnd("run-1");
        assertThat(end.state()).isEqualTo(State.FAILED);
        assertThat(states(end)).containsSubsequence(State.RUNNING, State.ROLLING_BACK, State.FAILED);
        assertThat(end.error()).isNotNull();
        assertThat(end.rollback()).isNotNull();
        assertThat(end.rollback().state()).isEqualTo(RollbackResult.State.SUCCEEDED);
        assertThat(end.rollback().sinks()).singleElement().satisfies(s -> assertThat(s.mode())
                .isEqualTo("staging-swap"));
        assertThat(Probe.get(probe).rollbackCalls).containsExactly("prepare run-1", "rollback run-1");
    }

    @Test
    void leavesARunTheServerRetriesToItsRequestAndRunsAFailedRollbackAgain() throws Exception {
        String probe = job("fails", "rows: 20, splits: 2", ", fail-at: 5", "");
        dispatcher.submit(submission("run-1", "fails", 1, true));
        Dispatcher.RunStatus failed = awaitEnd("run-1");
        assertThat(failed.state()).isEqualTo(State.FAILED);
        assertThat(states(failed)).doesNotContain(State.ROLLING_BACK);
        assertThat(Probe.get(probe).rollbackCalls).containsExactly("prepare run-1");

        Probe.get(probe).rollbackFailures.set(1);
        dispatcher.rollback(submission("run-1", "fails", 1, true), State.FAILED, failed.error());
        Dispatcher.RunStatus first = awaitEnd("run-1");
        assertThat(first.state()).isEqualTo(State.FAILED);
        assertThat(first.rollback().state()).isEqualTo(RollbackResult.State.FAILED);
        assertThat(first.rollback().firstError().code()).isEqualTo(ErrorCode.ROLLBACK_FAILED);
        assertThat(first.error().code())
                .as("the run keeps its own error")
                .isEqualTo(failed.error().code());

        dispatcher.rollback(submission("run-1", "fails", 1, true), State.FAILED, failed.error());
        Dispatcher.RunStatus again = awaitEnd("run-1");
        assertThat(states(again)).containsExactly(State.QUEUE, State.ROLLING_BACK, State.FAILED);
        assertThat(again.rollback().state()).isEqualTo(RollbackResult.State.SUCCEEDED);
        assertThat(Probe.get(probe).rollbackCalls)
                .containsExactly("prepare run-1", "rollback failed run-1", "rollback run-1");
    }

    @Test
    void rollsBackACancelWithRollbackAndATimeout() throws Exception {
        String cancelled = job("block", "block: cancel", "", "");
        dispatcher.submit(submission("run-1", "block", 1, true));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (dispatcher.status("run-1").state() != State.RUNNING) {
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(5);
        }
        dispatcher.cancel("run-1", "stop it", true);
        Dispatcher.RunStatus end = awaitEnd("run-1");
        assertThat(end.state()).isEqualTo(State.CANCELLED);
        assertThat(states(end)).containsSubsequence(State.CANCELLING, State.ROLLING_BACK, State.CANCELLED);
        assertThat(Probe.get(cancelled).rollbackCalls).containsExactly("prepare run-1", "rollback run-1");

        String timed = job("slow", "endless: true", "", "timeout: { run: 1s }");
        dispatcher.submit(submission("run-2", "slow", 1, true));
        Dispatcher.RunStatus timeout = awaitEnd("run-2");
        assertThat(timeout.state()).isEqualTo(State.TIMEOUT);
        assertThat(states(timeout)).contains(State.ROLLING_BACK);
        assertThat(Probe.get(timed).rollbackCalls).containsExactly("prepare run-2", "rollback run-2");
    }

    @Test
    void aCancelWhoseRollbackFailsEndsFailedAndAnAttemptThatStartsOverRollsBackFirst() throws Exception {
        String probe = job("block", "block: cancel", "", "");
        Probe.get(probe).rollbackFailures.set(1);
        dispatcher.submit(submission("run-1", "block", 1, false));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (dispatcher.status("run-1").state() != State.RUNNING) {
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(5);
        }
        dispatcher.cancel("run-1", "stop it", true);
        Dispatcher.RunStatus end = awaitEnd("run-1");
        assertThat(end.state()).isEqualTo(State.FAILED);
        assertThat(end.error().code()).isEqualTo(ErrorCode.ROLLBACK_FAILED);

        String again = job("ok", "rows: 10, splits: 1", "", "");
        dispatcher.submit(submission("run-3", "ok", 2, false));
        assertThat(awaitEnd("run-3").state()).isEqualTo(State.SUCCESS);
        assertThat(Probe.get(again).rollbackCalls)
                .as("a second attempt from the start takes the first one's rows back first")
                .containsExactly("rollback run-3", "prepare run-3", "finalize run-3");
    }

    @Test
    void aSwapLeavesTheTargetAsItIsUntilItSucceedsSoATruncateIsSkipped() throws Exception {
        String swapped = job("swap", "rows: 5, splits: 1", ", prepare: true, data-save-mode: TRUNCATE", "");
        dispatcher.submit(submission("run-1", "swap", 1, false));
        assertThat(awaitEnd("run-1").state()).isEqualTo(State.SUCCESS);
        assertThat(Probe.get(swapped).events).contains("save mode: create").doesNotContain("save mode: truncate");

        String deleting = job(
                "delete",
                "rows: 5, splits: 1",
                ", prepare: true, data-save-mode: TRUNCATE, rollback.strategy: delete-by-run",
                "");
        dispatcher.submit(submission("run-2", "delete", 1, false));
        assertThat(awaitEnd("run-2").state()).isEqualTo(State.SUCCESS);
        assertThat(Probe.get(deleting).events)
                .as("other strategies keep the truncate")
                .contains("save mode: truncate");
    }
}
