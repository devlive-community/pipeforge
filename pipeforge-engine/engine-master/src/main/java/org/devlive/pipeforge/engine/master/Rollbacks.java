/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.master;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.devlive.pipeforge.api.capability.SupportsRollback;
import org.devlive.pipeforge.api.factory.FactoryContext;
import org.devlive.pipeforge.api.factory.SinkFactory;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.ErrorScope;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.core.plan.JobPlan;
import org.devlive.pipeforge.core.plan.PlannedNode;
import org.devlive.pipeforge.engine.api.RollbackResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Calls {@link SupportsRollback} of the sinks of a run that roll back ({@code on-failure:
 * rollback}), on the job master, with each plugin's class loader, on a sink created for the call
 * (failure handling design, section 4.5).
 */
final class Rollbacks {

    private static final Logger LOG = LoggerFactory.getLogger(Rollbacks.class);

    private final JobPlan plan;
    private final String runId;
    private final Function<PlannedNode, FactoryContext> contexts;

    Rollbacks(JobPlan plan, String runId, Function<PlannedNode, FactoryContext> contexts) {
        this.plan = plan;
        this.runId = runId;
        this.contexts = contexts;
    }

    /** The sinks that roll back, in the order of the plan. */
    List<PlannedNode> sinks() {
        return plan.nodes().stream().filter(n -> n.rollback() != null).toList();
    }

    boolean any() {
        return !sinks().isEmpty();
    }

    /** Gets every sink ready for the run to write; the first failure fails the run. */
    void prepare() {
        for (PlannedNode node : sinks()) {
            call(node, "prepare the rollback", (sink, mode) -> sink.prepare(mode, runId), ErrorCode.SINK_FAILED);
        }
    }

    /** Makes what the run wrote the targets'; the first failure fails the run. */
    void finalizeSuccess() {
        for (PlannedNode node : sinks()) {
            call(
                    node,
                    "finalize what the run wrote",
                    (sink, mode) -> sink.finalizeSuccess(mode, runId),
                    ErrorCode.COMMIT_FAILED);
        }
    }

    /** Takes back what the run wrote, in every sink, also after one of them failed. */
    RollbackResult rollback(Clock clock) {
        java.time.Instant started = clock.instant();
        List<RollbackResult.Sink> results = new ArrayList<>();
        boolean failed = false;
        for (PlannedNode node : sinks()) {
            String mode = java.util.Objects.requireNonNull(node.rollback()).modeId();
            try {
                call(node, "roll back", (sink, m) -> sink.rollback(m, runId), ErrorCode.ROLLBACK_FAILED);
                results.add(new RollbackResult.Sink(node.id(), mode, RollbackResult.State.SUCCEEDED, null));
                LOG.info("Run {}: {} rolled back ({})", runId, node.id(), mode);
            } catch (PipeForgeException e) {
                failed = true;
                PipeForgeException error = e.code().equals(ErrorCode.ROLLBACK_FAILED)
                        ? e
                        : failure(node, ErrorCode.ROLLBACK_FAILED, e.getMessage(), e);
                results.add(new RollbackResult.Sink(node.id(), mode, RollbackResult.State.FAILED, error));
                LOG.error("Run {}: {} could not roll back ({})", runId, node.id(), mode, e);
            }
        }
        return new RollbackResult(
                failed ? RollbackResult.State.FAILED : RollbackResult.State.SUCCEEDED,
                started,
                clock.instant(),
                results);
    }

    @FunctionalInterface
    private interface Action {
        void run(SupportsRollback sink, SupportsRollback.Mode mode) throws Exception;
    }

    private void call(PlannedNode node, String operation, Action action, ErrorCode code) {
        SupportsRollback.Mode mode =
                java.util.Objects.requireNonNull(node.rollback()).mode();
        SinkFactory factory = (SinkFactory) node.component().factory();
        try {
            node.component().call(operation, () -> {
                Object sink = factory.createSink(contexts.apply(node));
                if (!(sink instanceof SupportsRollback rolling)) {
                    throw new IllegalStateException("the sink of " + node.id() + " does not roll back");
                }
                action.run(rolling, mode);
                return null;
            });
        } catch (PipeForgeException e) {
            if (e.code().equals(ErrorCode.PLUGIN_CALL_FAILED) && e.getCause() != null) {
                throw failure(node, code, operation + ": " + e.getCause().getMessage(), e.getCause());
            }
            throw e;
        }
    }

    private PipeForgeException failure(PlannedNode node, ErrorCode code, String reason, Throwable cause) {
        return PipeForgeException.of(code)
                .param("node", node.id())
                .param("reason", String.valueOf(reason))
                .scope(ErrorScope.node(node.id()).withJob(plan.name()).withRun(runId))
                .cause(cause)
                .build();
    }
}
