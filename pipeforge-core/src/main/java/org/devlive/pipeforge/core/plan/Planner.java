/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.core.plan;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.devlive.pipeforge.api.capability.DeclaresProgress;
import org.devlive.pipeforge.api.capability.RollbackOptions;
import org.devlive.pipeforge.api.capability.SaveModeOptions;
import org.devlive.pipeforge.api.capability.SupportsResume;
import org.devlive.pipeforge.api.capability.SupportsRollback;
import org.devlive.pipeforge.api.capability.SupportsSaveMode;
import org.devlive.pipeforge.api.capability.SupportsUpsert;
import org.devlive.pipeforge.api.expression.ExpressionCompiler;
import org.devlive.pipeforge.api.factory.EngineKind;
import org.devlive.pipeforge.api.factory.Factory;
import org.devlive.pipeforge.api.factory.FactoryContext;
import org.devlive.pipeforge.api.factory.JobContext;
import org.devlive.pipeforge.api.factory.SinkFactory;
import org.devlive.pipeforge.api.factory.SourceFactory;
import org.devlive.pipeforge.api.factory.TransformFactory;
import org.devlive.pipeforge.api.option.Option;
import org.devlive.pipeforge.api.option.OptionRule;
import org.devlive.pipeforge.api.option.OptionType;
import org.devlive.pipeforge.api.option.OptionViolation;
import org.devlive.pipeforge.api.option.ReadonlyConfig;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.sink.Sink;
import org.devlive.pipeforge.api.sink.SinkContext;
import org.devlive.pipeforge.api.source.Boundedness;
import org.devlive.pipeforge.api.source.Source;
import org.devlive.pipeforge.api.source.SourceContext;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.api.transform.Transform;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.ErrorScope;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.core.dirty.DirtyPolicy;
import org.devlive.pipeforge.core.expression.EngineExpressions;
import org.devlive.pipeforge.core.job.Delivery;
import org.devlive.pipeforge.core.job.EnvOptions;
import org.devlive.pipeforge.core.job.InputPartition;
import org.devlive.pipeforge.core.job.JobDefinition;
import org.devlive.pipeforge.core.job.JobMode;
import org.devlive.pipeforge.core.job.NodeDefinition;
import org.devlive.pipeforge.core.job.NodeKind;
import org.devlive.pipeforge.core.job.Suggestions;
import org.jspecify.annotations.Nullable;

/**
 * Turns a {@link JobDefinition} into a {@link JobPlan}:
 *
 * <ol>
 *   <li>checks the inputs of every node, that the graph has no cycle and that every node leads to
 *       a sink;
 *   <li>resolves the component of every node and merges its options: node, then env defaults
 *       ({@code env.source.*}), then cluster defaults, then the plugin defaults;
 *   <li>validates the options with the plugin's {@link OptionRule};
 *   <li>derives the schemas in topological order: the tables of each source, the output of each
 *       transform for its merged inputs, and lets each sink check what it receives;
 *   <li>derives the job mode from the sources and checks the delivery guarantee of the sinks.
 * </ol>
 *
 * <p>The first problem found is thrown as a {@link PipeForgeException} with its error code.
 */
public final class Planner {

    private final ComponentProvider components;
    private final ReadonlyConfig cluster;

    /**
     * @param components where node components come from
     * @param cluster cluster defaults in the env form: {@code parallelism}, {@code delivery},
     *     {@code source.fetch-size}, ...
     */
    public Planner(ComponentProvider components, ReadonlyConfig cluster) {
        this.components = components;
        this.cluster = cluster;
    }

    public Planner(ComponentProvider components) {
        this(components, ReadonlyConfig.empty());
    }

    public JobPlan plan(JobDefinition job) {
        Map<String, NodeDefinition> nodes = new LinkedHashMap<>();
        job.nodes().forEach(n -> nodes.put(n.id(), n));
        checkInputs(nodes);
        List<NodeDefinition> order = topologicalOrder(nodes);
        checkConnected(nodes);

        int parallelism = setting(job, EnvOptions.PARALLELISM);
        Delivery delivery = setting(job, EnvOptions.DELIVERY);
        JobContext context = new JobContext(job.name(), parallelism, job.timeZone());
        List<String> warnings = new ArrayList<>();
        Set<String> declared = new HashSet<>();
        Map<String, PlannedNode> planned = new LinkedHashMap<>();
        Recovery recovery = new Recovery(new HashSet<>(), new LinkedHashMap<>());
        Map<String, Object> instances = new HashMap<>();
        for (NodeDefinition node : order) {
            try {
                planned.put(
                        node.id(),
                        planNode(job, node, context, delivery, planned, declared, warnings, recovery, instances));
            } catch (PipeForgeException e) {
                throw atNode(e, node.id());
            }
        }
        pushDownFilters(planned, instances, context);
        warnUnusedDefaults(job, declared, warnings);

        JobMode written =
                job.env().contains(EnvOptions.MODE) ? job.env().get(EnvOptions.MODE) : cluster.get(EnvOptions.MODE);
        boolean unbounded = planned.values().stream().anyMatch(n -> n.boundedness() == Boundedness.UNBOUNDED);
        if (written == JobMode.BATCH && unbounded) {
            PlannedNode source = planned.values().stream()
                    .filter(n -> n.boundedness() == Boundedness.UNBOUNDED)
                    .findFirst()
                    .orElseThrow();
            throw PipeForgeException.of(ErrorCode.BOUNDEDNESS_MISMATCH)
                    .param("node", source.id())
                    .scope(ErrorScope.node(source.id()))
                    .build();
        }
        JobMode mode = written != null ? written : unbounded ? JobMode.STREAMING : JobMode.BATCH;
        if (mode == JobMode.STREAMING) {
            planned.values().stream()
                    .filter(n -> n.rollback() != null)
                    .findFirst()
                    .ifPresent(n -> {
                        throw PipeForgeException.of(ErrorCode.OPTION_INVALID)
                                .param("option", RollbackOptions.ON_FAILURE.key())
                                .param("node", n.id())
                                .param("value", "rollback")
                                .param(
                                        "reason",
                                        "a streaming job never ends to roll back; its sinks keep their data"
                                                + " consistent with two-phase commit or idempotent writes")
                                .scope(ErrorScope.node(n.id()))
                                .build();
                    });
        }
        DirtyPolicy dirty = dirty(job, warnings);
        CheckpointSettings checkpoint = checkpoint(job, mode);
        warnPartitions(List.copyOf(planned.values()), warnings);
        warnLargeObjects(List.copyOf(planned.values()), warnings);
        warnDuplicates(planned, recovery, checkpoint, warnings);
        return new JobPlan(
                job.name(),
                job.description(),
                EngineKind.NATIVE,
                mode,
                written == null,
                delivery,
                parallelism,
                job.timeZone(),
                job.variables(),
                List.copyOf(planned.values()),
                warnings,
                dirty,
                new RateLimit(
                        job.env().getOptional(EnvOptions.LIMIT_ROWS).orElse(0L),
                        job.env().getOptional(EnvOptions.LIMIT_BYTES).orElse(0L)),
                checkpoint,
                restart(job, warnings),
                retry(job),
                timeout(job, checkpoint, warnings));
    }

    private static TimeoutSettings timeout(JobDefinition job, CheckpointSettings checkpoint, List<String> warnings) {
        var env = job.env();
        TimeoutSettings timeout = new TimeoutSettings(
                env.getOptional(EnvOptions.TIMEOUT_RUN).orElse(null),
                env.getOptional(EnvOptions.TIMEOUT_QUEUE).orElse(null),
                env.get(EnvOptions.TIMEOUT_ACTION));
        if (timeout.action() == TimeoutSettings.Action.SAVEPOINT && !checkpoint.enabled()) {
            warnings.add("env.timeout.action savepoint needs checkpoints; the run is cancelled when its time is up");
        } else if (timeout.action() == TimeoutSettings.Action.SAVEPOINT && timeout.run() == null) {
            warnings.add("env.timeout.action has no effect without env.timeout.run");
        }
        return timeout;
    }

    private static RetrySettings retry(JobDefinition job) {
        var env = job.env();
        return new RetrySettings(
                env.get(EnvOptions.RETRY_ATTEMPTS),
                env.get(EnvOptions.RETRY_BACKOFF_INITIAL),
                env.get(EnvOptions.RETRY_BACKOFF_MAX),
                env.get(EnvOptions.RETRY_BACKOFF_MULTIPLIER),
                env.get(EnvOptions.RETRY_ON),
                env.get(EnvOptions.RETRY_RESUME),
                env.getOptional(EnvOptions.RETRY_WITHIN).orElse(null));
    }

    /** The restart settings; options the strategy does not use are reported as warnings. */
    private static RestartSettings restart(JobDefinition job, List<String> warnings) {
        var env = job.env();
        RestartSettings.Strategy strategy = env.get(EnvOptions.RESTART_STRATEGY);
        List<org.devlive.pipeforge.api.option.Option<?>> used =
                switch (strategy) {
                    case NONE -> List.of();
                    case FIXED_DELAY -> List.of(EnvOptions.RESTART_ATTEMPTS, EnvOptions.RESTART_DELAY);
                    case EXPONENTIAL_BACKOFF -> List.of(
                            EnvOptions.RESTART_INITIAL,
                            EnvOptions.RESTART_MAX,
                            EnvOptions.RESTART_MULTIPLIER,
                            EnvOptions.RESTART_RESET_AFTER);
                    case FAILURE_RATE -> List.of(
                            EnvOptions.RESTART_MAX_FAILURES, EnvOptions.RESTART_INTERVAL, EnvOptions.RESTART_DELAY);
                };
        for (var option : List.of(
                EnvOptions.RESTART_ATTEMPTS,
                EnvOptions.RESTART_DELAY,
                EnvOptions.RESTART_INITIAL,
                EnvOptions.RESTART_MAX,
                EnvOptions.RESTART_MULTIPLIER,
                EnvOptions.RESTART_RESET_AFTER,
                EnvOptions.RESTART_MAX_FAILURES,
                EnvOptions.RESTART_INTERVAL)) {
            if (env.contains(option) && !used.contains(option)) {
                warnings.add("env." + option.key() + " has no effect with restart.strategy " + strategy.id());
            }
        }
        return new RestartSettings(
                strategy,
                env.get(EnvOptions.RESTART_ATTEMPTS),
                env.get(EnvOptions.RESTART_DELAY),
                env.get(EnvOptions.RESTART_INITIAL),
                env.get(EnvOptions.RESTART_MAX),
                env.get(EnvOptions.RESTART_MULTIPLIER),
                env.get(EnvOptions.RESTART_RESET_AFTER),
                env.get(EnvOptions.RESTART_MAX_FAILURES),
                env.get(EnvOptions.RESTART_INTERVAL));
    }

    private static CheckpointSettings checkpoint(JobDefinition job, JobMode mode) {
        var env = job.env();
        return new CheckpointSettings(
                env.get(EnvOptions.CHECKPOINT_ENABLED),
                env.getOptional(EnvOptions.CHECKPOINT_INTERVAL).orElse(CheckpointSettings.defaultInterval(mode)),
                env.get(EnvOptions.CHECKPOINT_TIMEOUT),
                env.get(EnvOptions.CHECKPOINT_MIN_PAUSE),
                env.get(EnvOptions.CHECKPOINT_MAX_CONCURRENT),
                env.get(EnvOptions.CHECKPOINT_TOLERABLE_FAILURES),
                env.get(EnvOptions.CHECKPOINT_RETAINED),
                env.get(EnvOptions.CHECKPOINT_EXTERNALIZED),
                env.get(EnvOptions.CHECKPOINT_ON_FINISH));
    }

    private DirtyPolicy dirty(JobDefinition job, List<String> warnings) {
        DirtyPolicy.Mode policy = setting(job, EnvOptions.DIRTY_POLICY);
        boolean limited = job.env().contains(EnvOptions.DIRTY_MAX_ROWS);
        if (limited && policy == DirtyPolicy.Mode.FAIL) {
            warnings.add("env.dirty.max-rows has no effect with dirty.policy fail: the first bad row fails the job");
        }
        return new DirtyPolicy(policy, limited ? job.env().get(EnvOptions.DIRTY_MAX_ROWS) : -1);
    }

    private <T> T setting(JobDefinition job, Option<T> option) {
        if (job.env().contains(option)) {
            return job.env().get(option);
        }
        T value = cluster.get(option);
        if (value == null) {
            throw new IllegalStateException("No default for " + option.key());
        }
        return value;
    }

    /**
     * The error with {@code node} in its scope when it names no node yet, e.g. a plugin that is not
     * installed, so that editors can point at the node.
     */
    static PipeForgeException atNode(PipeForgeException error, String node) {
        if (error.scope().node() != null) {
            return error;
        }
        PipeForgeException.Builder builder = PipeForgeException.of(error.code())
                .scope(error.scope().withNode(node))
                .kind(error.kind())
                .cause(error.getCause());
        error.params().forEach(builder::param);
        return builder.build();
    }

    // ------------------------------------------------------------------ graph

    private static void checkInputs(Map<String, NodeDefinition> nodes) {
        for (NodeDefinition node : nodes.values()) {
            Set<String> seen = new HashSet<>();
            for (String input : node.inputs()) {
                String reason = null;
                NodeDefinition upstream = nodes.get(input);
                if (input.equals(node.id())) {
                    reason = "a node cannot read its own output";
                } else if (upstream == null) {
                    List<String> producers = nodes.values().stream()
                            .filter(n -> n.kind() != NodeKind.SINK)
                            .map(NodeDefinition::id)
                            .toList();
                    reason = Suggestions.withSuggestion("the job has no node with this id", input, producers);
                } else if (upstream.kind() == NodeKind.SINK) {
                    reason = "'" + input + "' is a sink and produces no data";
                } else if (!seen.add(input)) {
                    reason = "the input is listed twice";
                }
                if (reason != null) {
                    throw PipeForgeException.of(ErrorCode.INPUT_INVALID)
                            .param("node", node.id())
                            .param("input", input)
                            .param("reason", reason)
                            .scope(ErrorScope.node(node.id()))
                            .build();
                }
            }
        }
    }

    /** Kahn's algorithm; ready nodes are taken in the order written. Throws on a cycle. */
    private static List<NodeDefinition> topologicalOrder(Map<String, NodeDefinition> nodes) {
        Map<String, Integer> pending = new LinkedHashMap<>();
        nodes.values().forEach(n -> pending.put(n.id(), n.inputs().size()));
        List<NodeDefinition> order = new ArrayList<>();
        Set<String> done = new HashSet<>();
        boolean progress = true;
        while (progress) {
            progress = false;
            for (NodeDefinition node : nodes.values()) {
                if (!done.contains(node.id()) && done.containsAll(node.inputs())) {
                    done.add(node.id());
                    order.add(node);
                    progress = true;
                    break;
                }
            }
        }
        if (order.size() < nodes.size()) {
            throw PipeForgeException.of(ErrorCode.DAG_CYCLE)
                    .param("path", String.join(" -> ", cycle(nodes, done)))
                    .build();
        }
        return order;
    }

    /** A cycle among the nodes that could not be ordered, as a path that ends where it starts. */
    private static List<String> cycle(Map<String, NodeDefinition> nodes, Set<String> done) {
        String start = nodes.keySet().stream()
                .filter(id -> !done.contains(id))
                .findFirst()
                .orElseThrow();
        List<String> path = new ArrayList<>();
        String current = start;
        while (!path.contains(current)) {
            path.add(current);
            NodeDefinition node = nodes.get(current);
            current = node.inputs().stream()
                    .filter(i -> !done.contains(i))
                    .findFirst()
                    .orElseThrow();
        }
        // The walk follows inputs upstream; reverse it to follow the data, starting at the node written first.
        List<String> loop = new ArrayList<>(path.subList(path.indexOf(current), path.size()));
        Collections.reverse(loop);
        List<String> written = new ArrayList<>(nodes.keySet());
        String first =
                loop.stream().min(Comparator.comparingInt(written::indexOf)).orElseThrow();
        Collections.rotate(loop, -loop.indexOf(first));
        loop.add(first);
        return loop;
    }

    /** Every source and transform must lead to a sink. */
    private static void checkConnected(Map<String, NodeDefinition> nodes) {
        Set<String> reaches = new LinkedHashSet<>();
        Deque<String> queue = new ArrayDeque<>();
        nodes.values().stream().filter(n -> n.kind() == NodeKind.SINK).forEach(n -> queue.add(n.id()));
        while (!queue.isEmpty()) {
            String id = queue.poll();
            if (reaches.add(id)) {
                queue.addAll(nodes.get(id).inputs());
            }
        }
        for (NodeDefinition node : nodes.values()) {
            if (!reaches.contains(node.id())) {
                throw PipeForgeException.of(ErrorCode.NODE_DISCONNECTED)
                        .param("node", node.id())
                        .scope(ErrorScope.node(node.id()))
                        .build();
            }
        }
    }

    // ------------------------------------------------------------------ filter push-down

    /**
     * Offers the conditions of a filter right after a source to the source (design 30 section 7):
     * when the filter is the only node that reads the source, the source supports {@link
     * org.devlive.pipeforge.api.capability.SupportsFilterPushDown} and the filter {@link
     * org.devlive.pipeforge.api.capability.FiltersRows}, every deterministic part of the condition of
     * each table that reads only columns is offered; what the source accepts is recorded on it.
     */
    private static void pushDownFilters(
            Map<String, PlannedNode> planned, Map<String, Object> instances, JobContext context) {
        EngineExpressions expressions = EngineExpressions.planning(context.timeZone());
        for (PlannedNode filter : List.copyOf(planned.values())) {
            if (filter.kind() != NodeKind.TRANSFORM
                    || filter.inputs().size() != 1
                    || !(instances.get(filter.id()) instanceof org.devlive.pipeforge.api.capability.FiltersRows rows)) {
                continue;
            }
            PlannedNode source = planned.get(filter.inputs().get(0));
            if (source == null
                    || source.kind() != NodeKind.SOURCE
                    || !(instances.get(source.id())
                            instanceof org.devlive.pipeforge.api.capability.SupportsFilterPushDown pushing)
                    || planned.values().stream()
                                    .filter(n -> n.inputs().contains(source.id()))
                                    .count()
                            != 1) {
                continue;
            }
            Map<TableId, PushedFilter> pushed = new LinkedHashMap<>();
            for (CatalogTable table : source.outputTables()) {
                String condition = filter.component()
                        .call("read the condition of " + filter.id(), () -> rows.condition(table.id()));
                if (condition == null) {
                    continue;
                }
                List<org.devlive.pipeforge.api.expression.FilterExpression> offered =
                        expressions.conjuncts(condition, table.columns());
                if (offered.isEmpty()) {
                    continue;
                }
                List<org.devlive.pipeforge.api.expression.FilterExpression> remaining = source.component()
                        .call("offer filters to " + source.id(), () -> pushing.applyFilters(table.id(), offered));
                List<org.devlive.pipeforge.api.expression.FilterExpression> applied =
                        PushedFilter.applied(offered, remaining == null ? List.of() : remaining);
                if (!applied.isEmpty()) {
                    pushed.put(table.id(), new PushedFilter(condition, applied));
                }
            }
            if (!pushed.isEmpty()) {
                planned.put(source.id(), source.withPushedFilters(pushed));
            }
        }
    }

    // ------------------------------------------------------------------ nodes

    private PlannedNode planNode(
            JobDefinition job,
            NodeDefinition node,
            JobContext context,
            Delivery delivery,
            Map<String, PlannedNode> planned,
            Set<String> declared,
            List<String> warnings,
            Recovery recovery,
            Map<String, Object> instances) {
        Component component = components.resolve(node.kind(), node.type(), node.plugin());
        Factory factory = component.factory();
        OptionRule rule = component.call("read the options of " + node.type(), factory::optionRule);
        Map<String, Object> values = new LinkedHashMap<>(node.options());
        // what a sink does when its run fails is the engine's to read, not the plugin's
        Map<String, Object> failure = new LinkedHashMap<>();
        if (node.kind() == NodeKind.SINK) {
            for (Option<?> option : RollbackOptions.ALL) {
                Object value = values.remove(option.key());
                if (value != null) {
                    failure.put(option.key(), value);
                }
            }
        }
        List<PlannedOption> options = new ArrayList<>();
        Map<String, OptionOrigin> origins = new LinkedHashMap<>();
        node.options().keySet().forEach(k -> origins.put(k, OptionOrigin.NODE));
        ReadonlyConfig written = ReadonlyConfig.of(node.options());
        for (Option<?> option : rule.options()) {
            declared.add(node.kind().id() + "." + option.key());
            if (written.contains(option)) {
                continue;
            }
            String prefix = node.kind().id() + "." + option.key();
            if (!copyDefault(job.env(), prefix, option, values, origins, OptionOrigin.ENV)) {
                copyDefault(cluster, prefix, option, values, origins, OptionOrigin.CLUSTER);
            }
        }
        ReadonlyConfig config = ReadonlyConfig.of(values);
        List<OptionViolation> violations = rule.validate(config, node.id());
        if (!violations.isEmpty()) {
            throw violations.get(0).toException();
        }
        ReadonlyConfig onFailure = ReadonlyConfig.of(failure);
        List<OptionViolation> failureViolations = OptionRule.builder()
                .optional(RollbackOptions.ALL.toArray(Option<?>[]::new))
                .build()
                .validate(onFailure, node.id());
        if (!failureViolations.isEmpty()) {
            throw failureViolations.get(0).toException();
        }
        SinkRollback rollback = null;
        Set<String> sensitive = new HashSet<>();
        for (Option<?> option : rule.options()) {
            if (option.isSensitive()) {
                sensitive.add(option.key());
                sensitive.addAll(option.deprecatedKeys());
            }
        }
        origins.forEach((key, origin) -> {
            boolean secret = sensitive.contains(key);
            options.add(new PlannedOption(key, secret ? OptionRule.MASK : values.get(key), origin, secret));
        });
        for (Option<?> option : rule.options()) {
            if (!config.contains(option) && option.hasDefault()) {
                options.add(new PlannedOption(
                        option.key(), option.defaultValue(), OptionOrigin.DEFAULT, option.isSensitive()));
            }
        }

        int parallelism = node.parallelism() != null ? node.parallelism() : context.parallelism();
        checkPartitions(node, parallelism, planned);
        Map<String, List<CatalogTable>> upstream = new LinkedHashMap<>();
        node.inputs().forEach(input -> upstream.put(input, planned.get(input).outputTables()));
        List<CatalogTable> inputTables =
                SchemaMerger.merge(node.id(), upstream, setting(job, EnvOptions.SCHEMA_MERGE_CONFLICT), warnings);
        FactoryContext factoryContext = new PlanningContext(
                node.id(),
                config,
                context,
                inputTables,
                component.classLoader(),
                EngineExpressions.planning(context.timeZone()));

        Boundedness boundedness = null;
        List<CatalogTable> outputTables = List.of();
        List<SupportsSaveMode.Plan> saveModes = List.of();
        switch (node.kind()) {
            case SOURCE -> {
                Source<?, ?> source = component.call(
                        "create source " + node.id(), () -> ((SourceFactory) factory).createSource(factoryContext));
                SourceContext sourceContext = new PlanningSourceContext(context, component.classLoader());
                outputTables = tables(component.call(
                        "derive the tables of " + node.id(), () -> source.producedTables(sourceContext)));
                boundedness = component.call("read the boundedness of " + node.id(), source::boundedness);
                instances.put(node.id(), source);
                if (source instanceof SupportsResume<?>) {
                    recovery.resuming().add(node.id());
                }
            }
            case TRANSFORM -> {
                Transform transform = component.call("create transform " + node.id(), () -> ((TransformFactory) factory)
                        .createTransform(factoryContext));
                outputTables = withoutPassedOrigins(
                        inputTables,
                        tables(component.call(
                                "derive the tables of " + node.id(), () -> transform.transformSchema(inputTables))));
                instances.put(node.id(), transform);
            }
            case SINK -> {
                Sink<?, ?> sink = component.call(
                        "create sink " + node.id(), () -> ((SinkFactory) factory).createSink(factoryContext));
                rollback = rollback(node, component, sink, onFailure, warnings);
                SinkContext sinkContext = new PlanningSinkContext(context, node.id(), component.classLoader());
                component.call("validate the input of " + node.id(), () -> {
                    sink.validate(inputTables, sinkContext);
                    return null;
                });
                if (sink instanceof SupportsSaveMode saving) {
                    SupportsSaveMode.SchemaSaveMode schemaMode = config.get(SaveModeOptions.SAVE_MODE);
                    SupportsSaveMode.DataSaveMode dataMode = config.get(SaveModeOptions.DATA_SAVE_MODE);
                    List<SupportsSaveMode.Plan> prepared = component.call(
                            "plan the save mode of " + node.id(),
                            () -> saving.planSaveMode(schemaMode, dataMode, inputTables, sinkContext));
                    saveModes = prepared == null ? List.of() : List.copyOf(prepared);
                    for (SupportsSaveMode.Plan table : saveModes) {
                        table.warnings()
                                .forEach(w ->
                                        warnings.add("node '" + node.id() + "', table " + table.table() + ": " + w));
                    }
                }
                // the committer is read only where it matters: some sinks create theirs only to run
                boolean exactlyOnce = (delivery == Delivery.EXACTLY_ONCE || sink instanceof DeclaresProgress)
                        && exactlyOnce(component, node.id(), sink);
                if (delivery == Delivery.EXACTLY_ONCE && !exactlyOnce) {
                    throw PipeForgeException.of(ErrorCode.DELIVERY_UNSUPPORTED)
                            .param("node", node.id())
                            .param("guarantee", Delivery.AT_LEAST_ONCE.id())
                            .scope(ErrorScope.node(node.id()))
                            .build();
                }
                if (!exactlyOnce && sink instanceof DeclaresProgress declares) {
                    recovery.appending()
                            .put(
                                    node.id(),
                                    component.call("read the progress mode of " + node.id(), declares::progressMode));
                }
            }
        }
        if (node.kind() != NodeKind.SINK && outputTables.isEmpty()) {
            warnings.add("node '" + node.id() + "' produces no tables");
        }
        return new PlannedNode(
                node.id(),
                node.kind(),
                node.type(),
                component.plugin(),
                node.inputs(),
                node.inputsImplied(),
                parallelism,
                boundedness,
                config,
                options,
                inputTables,
                outputTables,
                component,
                node.partitions(),
                node.chain(),
                saveModes,
                rollback);
    }

    /**
     * How a sink takes back what a failed run wrote: none unless {@code on-failure: rollback}; a
     * warning, and none, when the sink cannot; the strategy written, which the sink must support, or
     * the first it supports.
     */
    private static @Nullable SinkRollback rollback(
            NodeDefinition node,
            Component component,
            Sink<?, ?> sink,
            ReadonlyConfig onFailure,
            List<String> warnings) {
        if (onFailure.get(RollbackOptions.ON_FAILURE) != RollbackOptions.OnFailure.ROLLBACK) {
            return null;
        }
        if (!(sink instanceof SupportsRollback rolling)) {
            warnings.add("node '" + node.id() + "' cannot roll back (its sink does not support it): a failed run"
                    + " keeps what it wrote there");
            return null;
        }
        Set<SupportsRollback.Mode> supported =
                component.call("read the rollback modes of " + node.id(), rolling::supportedRollbackModes);
        SupportsRollback.Mode mode = onFailure.get(RollbackOptions.STRATEGY);
        if (mode == null) {
            mode = java.util.Arrays.stream(SupportsRollback.Mode.values())
                    .filter(supported::contains)
                    .findFirst()
                    .orElse(null);
        }
        if (mode == null || !supported.contains(mode)) {
            throw PipeForgeException.of(ErrorCode.ROLLBACK_UNSUPPORTED)
                    .param("node", node.id())
                    .param("mode", mode == null ? "any" : SinkRollback.id(mode))
                    .scope(ErrorScope.node(node.id()))
                    .build();
        }
        return new SinkRollback(mode, onFailure.get(RollbackOptions.KEEP_STAGING));
    }

    /**
     * The partitioning written for the inputs of {@code node} can be applied: {@code forward} needs
     * the same parallelism on both sides, and the columns of {@code hash} must be in every table of
     * the input.
     */
    private static void checkPartitions(NodeDefinition node, int parallelism, Map<String, PlannedNode> planned) {
        node.partitions().forEach((input, partition) -> {
            PlannedNode upstream = planned.get(input);
            String reason = null;
            if (partition.kind() == InputPartition.Kind.FORWARD && upstream.parallelism() != parallelism) {
                reason = "forward needs the same parallelism on both sides, but '" + input + "' has "
                        + upstream.parallelism() + " and '" + node.id() + "' has " + parallelism
                        + "; use rebalance, hash or table";
            } else if (partition.kind() == InputPartition.Kind.HASH) {
                outer:
                for (CatalogTable table : upstream.outputTables()) {
                    for (String key : partition.keys()) {
                        if (table.column(key).isEmpty()) {
                            reason = Suggestions.withSuggestion(
                                    "the hash key '" + key + "' is not a column of " + table.id(),
                                    key,
                                    table.columnNames());
                            break outer;
                        }
                    }
                }
            }
            if (reason != null) {
                throw PipeForgeException.of(ErrorCode.INPUT_INVALID)
                        .param("node", node.id())
                        .param("input", input)
                        .param("reason", reason)
                        .scope(ErrorScope.node(node.id()))
                        .build();
            }
        });
    }

    /**
     * Warns, in a job whose sources may read large values as references ({@code lob: streaming}),
     * about the transforms and sinks whose plugins need every value in memory ({@code lob:
     * inline-only}): the engine turns the references into plain values before rows reach them, so
     * a large value of their text or binary columns is held whole, up to {@code task.max-row-bytes}.
     */
    private static void warnLargeObjects(List<PlannedNode> nodes, List<String> warnings) {
        List<String> streaming = nodes.stream()
                .filter(n -> n.kind() == NodeKind.SOURCE
                        && n.component().lob() == org.devlive.pipeforge.common.plugin.LobSupport.STREAMING)
                .map(PlannedNode::id)
                .toList();
        if (streaming.isEmpty()) {
            return;
        }
        for (PlannedNode node : nodes) {
            if (node.kind() == NodeKind.SOURCE
                    || node.component().lob() == org.devlive.pipeforge.common.plugin.LobSupport.STREAMING) {
                continue;
            }
            java.util.Set<String> columns = new java.util.LinkedHashSet<>();
            for (var table : node.inputTables()) {
                for (var column : table.columns()) {
                    switch (column.type().root()) {
                        case STRING, JSON, BYTES -> {
                            Integer length = column.type().length();
                            if (length == null || length > 256 * 1024) {
                                columns.add(column.name());
                            }
                        }
                        default -> {}
                    }
                }
            }
            if (!columns.isEmpty()) {
                warnings.add("node '" + node.id() + "' needs large values in memory (its plugin is lob: inline-only):"
                        + " values of " + String.join(", ", columns) + " larger than lob.inline-threshold that "
                        + String.join(", ", streaming) + " reads as large objects are held whole, up to"
                        + " task.max-row-bytes");
            }
        }
    }

    /**
     * Warns about written partitionings that change what a sink writes: {@code broadcast} into a
     * sink with several instances writes every row once per instance, and a partitioning other
     * than {@code hash} where the input may contain updates or deletes may apply the changes of one
     * key out of order.
     */
    private static void warnPartitions(List<PlannedNode> nodes, List<String> warnings) {
        Map<String, PlannedNode> byId = new HashMap<>();
        nodes.forEach(n -> byId.put(n.id(), n));
        var changes = Edges.mayChange(nodes);
        for (Edges.Link link : Edges.of(nodes, changes)) {
            PlannedNode to = byId.get(link.to());
            if (!link.specified() || to.kind() != NodeKind.SINK || to.parallelism() < 2) {
                continue;
            }
            InputPartition.Kind kind = link.partition().kind();
            if (kind == InputPartition.Kind.BROADCAST) {
                warnings.add("node '" + to.id() + "' receives every row of '" + link.from() + "' in each of its "
                        + to.parallelism() + " instances (broadcast), so it writes each row " + to.parallelism()
                        + " times");
            } else if (kind != InputPartition.Kind.HASH
                    && Edges.choose(byId.get(link.from()), to, changes).kind() == InputPartition.Kind.HASH) {
                warnings.add("node '" + to.id() + "' may write the changes of one key out of order: its input from '"
                        + link.from() + "' may contain updates or deletes and is partitioned by " + link.partition()
                        + " instead of hash");
            }
        }
    }

    /** Copies a default of the option from {@code from} (keys prefixed with the node kind). */
    private static boolean copyDefault(
            ReadonlyConfig from,
            String prefix,
            Option<?> option,
            Map<String, Object> values,
            Map<String, OptionOrigin> origins,
            OptionOrigin origin) {
        boolean copied = false;
        for (String key : from.keys()) {
            boolean entry = option.type() == OptionType.MAP && key.startsWith(prefix + ".");
            if (key.equals(prefix) || entry) {
                String target = option.key() + key.substring(prefix.length());
                values.put(target, from.raw(key));
                origins.put(target, origin);
                copied = true;
            }
        }
        return copied;
    }

    /** Warns about env defaults that no node of the kind declares. */
    private static void warnUnusedDefaults(JobDefinition job, Set<String> declared, List<String> warnings) {
        for (String key : job.env().keys()) {
            for (String prefix : EnvOptions.NODE_DEFAULT_PREFIXES) {
                if (key.startsWith(prefix + ".")
                        && declared.stream().noneMatch(d -> key.equals(d) || key.startsWith(d + "."))) {
                    warnings.add("env." + key + " is not an option of any " + prefix + " in the job");
                }
            }
        }
    }

    /**
     * The sources that resume their splits from a recorded position and the progress modes of the
     * sinks that declare one and neither commit in two phases nor write idempotently.
     */
    private record Recovery(Set<String> resuming, Map<String, DeclaresProgress.Mode> appending) {}

    /**
     * Warns about the sinks that write rows again after a failure (design 05 section 5): with
     * checkpoints, a restart reads on from the last checkpoint, so a sink that neither commits in
     * two phases nor writes idempotently writes the rows since then again, unless it keeps the
     * progress of its source's splits. Only sinks that can keep progress ({@link DeclaresProgress})
     * are warned about: for the others the at-least-once delivery says it. That needs the source to resume from a recorded position and
     * to run in one task with the sink: every node on the way has one input, that input has no other
     * consumer and the same parallelism. A sink that keeps progress only when the target allows it is
     * not warned about; its task logs a warning when it cannot.
     */
    private static void warnDuplicates(
            Map<String, PlannedNode> planned, Recovery recovery, CheckpointSettings checkpoint, List<String> warnings) {
        if (!checkpoint.enabled()) {
            return;
        }
        Map<String, Integer> consumers = Edges.consumers(planned.values());
        Map<String, Edges.Link> links = new HashMap<>();
        Edges.of(List.copyOf(planned.values())).forEach(l -> links.put(l.from() + "->" + l.to(), l));
        String prefix = "rows written since the last checkpoint (up to " + duration(checkpoint.interval())
                + ") may be written again after a failure: ";
        recovery.appending().forEach((id, mode) -> {
            String reason;
            if (mode == DeclaresProgress.Mode.NEVER) {
                reason = "node '" + id + "' keeps no progress with its options";
            } else {
                PlannedNode source = sourceInTask(planned, consumers, links, planned.get(id));
                if (source == null) {
                    reason = "node '" + id + "' keeps progress only in one task with its source, with the same"
                            + " parallelism and no other node between them reading from several inputs or"
                            + " sharing an input";
                } else if (source.boundedness() != Boundedness.BOUNDED
                        || !recovery.resuming().contains(source.id())) {
                    reason = "node '" + id + "' keeps progress, but source '" + source.id()
                            + "' cannot resume its splits from it";
                } else {
                    return;
                }
            }
            warnings.add(prefix + reason);
        });
    }

    /** The source that runs in one task with {@code node}, or null. */
    private static @Nullable PlannedNode sourceInTask(
            Map<String, PlannedNode> planned,
            Map<String, Integer> consumers,
            Map<String, Edges.Link> links,
            PlannedNode node) {
        PlannedNode current = node;
        while (current.kind() != NodeKind.SOURCE) {
            if (current.inputs().size() != 1) {
                return null;
            }
            PlannedNode input = planned.get(current.inputs().get(0));
            Edges.Link link = links.get(input.id() + "->" + current.id());
            if (!Edges.chained(input, current, link, consumers.getOrDefault(input.id(), 0))) {
                return null;
            }
            current = input;
        }
        return current;
    }

    /** A duration as {@code 90s}, {@code 5m} or {@code 1h30m}. */
    static String duration(java.time.Duration duration) {
        long seconds = duration.toSeconds();
        if (seconds == 0) {
            return duration.toMillis() + "ms";
        }
        StringBuilder out = new StringBuilder();
        if (seconds >= 3600) {
            out.append(seconds / 3600).append('h');
        }
        if (seconds % 3600 >= 60) {
            out.append(seconds % 3600 / 60).append('m');
        }
        if (seconds % 60 > 0) {
            out.append(seconds % 60).append('s');
        }
        return out.toString();
    }

    private static boolean exactlyOnce(Component component, String node, Sink<?, ?> sink) {
        if (sink instanceof SupportsUpsert) {
            return true;
        }
        return component.call(
                "read the committer of " + node, () -> sink.createCommitter().isPresent());
    }

    private static List<CatalogTable> tables(@Nullable List<CatalogTable> tables) {
        return tables == null ? List.of() : List.copyOf(tables);
    }

    private record PlanningContext(
            String nodeName,
            ReadonlyConfig options,
            JobContext job,
            List<CatalogTable> inputTables,
            ClassLoader classLoader,
            ExpressionCompiler expressions)
            implements FactoryContext {}

    private record PlanningSourceContext(JobContext job, ClassLoader classLoader) implements SourceContext {}

    private record PlanningSinkContext(JobContext job, String nodeName, ClassLoader classLoader)
            implements SinkContext {}

    /**
     * The tables a transform derived, without the origins of columns it passed on as they came: an
     * origin ({@link org.devlive.pipeforge.api.table.ColumnOrigins}) says what this transform did,
     * not what one before it did.
     */
    static List<CatalogTable> withoutPassedOrigins(List<CatalogTable> inputs, List<CatalogTable> outputs) {
        List<CatalogTable> cleaned = new ArrayList<>(outputs.size());
        for (CatalogTable table : outputs) {
            CatalogTable input = inputs.stream()
                    .filter(t -> t.id().equals(table.id()))
                    .findFirst()
                    .orElse(null);
            if (input == null) {
                cleaned.add(table);
                continue;
            }
            cleaned.add(table.withColumns(table.columns().stream()
                    .map(column -> {
                        boolean origin = org.devlive.pipeforge.api.table.ColumnOrigins.from(column)
                                        .isPresent()
                                || org.devlive.pipeforge.api.table.ColumnOrigins.by(column)
                                        .isPresent();
                        boolean passed = input.column(column.name())
                                .filter(column::equals)
                                .isPresent();
                        return origin && passed
                                ? org.devlive.pipeforge.api.table.ColumnOrigins.withOrigin(column, null, null)
                                : column;
                    })
                    .toList()));
        }
        return cleaned;
    }
}
