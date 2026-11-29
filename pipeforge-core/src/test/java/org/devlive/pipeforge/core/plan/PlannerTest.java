/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.core.plan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.devlive.pipeforge.core.TestComponents.ORDERS;
import static org.devlive.pipeforge.core.TestComponents.plan;

import java.util.List;
import java.util.Map;
import org.devlive.pipeforge.api.factory.EngineKind;
import org.devlive.pipeforge.api.option.ReadonlyConfig;
import org.devlive.pipeforge.api.source.Boundedness;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.api.table.Column;
import org.devlive.pipeforge.api.type.DataType;
import org.devlive.pipeforge.api.type.DataTypes;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.core.Errors;
import org.devlive.pipeforge.core.TestComponents;
import org.devlive.pipeforge.core.job.Delivery;
import org.devlive.pipeforge.core.job.JobMode;
import org.devlive.pipeforge.core.job.NodeKind;
import org.junit.jupiter.api.Test;

class PlannerTest {

    private static final String LINEAR =
            """
            version: 1
            name: orders
            env:
              parallelism: 2
              source: { fetch-size: 500, rows: 7 }
            source:
              - { id: src, type: fake, rows: 100, password: secret }
            transform:
              - { id: map, type: rename, from: name, to: customer }
            sink:
              - { id: out, type: console, parallelism: 1 }
            """;

    private static String job(String nodes) {
        return "version: 1\nname: t\n" + nodes;
    }

    @Test
    void plansNodesInTopologicalOrderWithSchemas() {
        JobPlan plan = plan(LINEAR);
        assertThat(plan.name()).isEqualTo("orders");
        assertThat(plan.engine()).isEqualTo(EngineKind.NATIVE);
        assertThat(plan.mode()).isEqualTo(JobMode.BATCH);
        assertThat(plan.modeDerived()).isTrue();
        assertThat(plan.delivery()).isEqualTo(Delivery.AT_LEAST_ONCE);
        assertThat(plan.parallelism()).isEqualTo(2);
        assertThat(plan.timeZone()).isEqualTo(TestComponents.SHANGHAI);
        assertThat(plan.nodes()).extracting(PlannedNode::id).containsExactly("src", "map", "out");
        assertThat(plan.nodes()).extracting(PlannedNode::parallelism).containsExactly(2, 2, 1);
        assertThat(plan.nodes(NodeKind.SOURCE))
                .extracting(PlannedNode::boundedness)
                .containsExactly(Boundedness.BOUNDED);
        assertThat(plan.downstream("src")).containsExactly("map");
        assertThat(plan.warnings()).isEmpty();

        PlannedNode src = plan.node("src").orElseThrow();
        assertThat(src.plugin()).isEqualTo(StaticComponents.PLUGIN);
        assertThat(src.inputTables()).isEmpty();
        assertThat(src.outputTables())
                .singleElement()
                .extracting(CatalogTable::id)
                .isEqualTo(ORDERS);

        PlannedNode map = plan.node("map").orElseThrow();
        assertThat(map.inputTables()).isEqualTo(src.outputTables());
        assertThat(map.outputTables().get(0).columnNames()).containsExactly("id", "customer", "amount", "created_at");
        assertThat(map.inputsImplied()).isTrue();

        PlannedNode out = plan.node("out").orElseThrow();
        assertThat(out.inputTables()).isEqualTo(map.outputTables());
        assertThat(out.outputTables()).isEmpty();
        assertThat(out.component().factory().identifier()).isEqualTo("console");
    }

    @Test
    void optionsComeFromTheNodeThenEnvThenClusterThenTheDefault() {
        ReadonlyConfig cluster =
                ReadonlyConfig.of(Map.of("source.fetch-size", 900, "source.table", "demo.orders", "sink.limit", 5));
        PlannedNode src = TestComponents.plan(LINEAR, cluster).node("src").orElseThrow();
        assertThat(src.config().toMap())
                .containsEntry("rows", 100L)
                .containsEntry("fetch-size", 500L)
                .containsEntry("table", "demo.orders");
        assertThat(src.options())
                .containsExactly(
                        new PlannedOption("rows", 100L, OptionOrigin.NODE, false),
                        new PlannedOption("password", "******", OptionOrigin.NODE, true),
                        new PlannedOption("table", "demo.orders", OptionOrigin.CLUSTER, false),
                        new PlannedOption("fetch-size", 500L, OptionOrigin.ENV, false));
        PlannedNode out = TestComponents.plan(LINEAR, cluster).node("out").orElseThrow();
        assertThat(out.options())
                .containsExactly(
                        new PlannedOption("limit", 5, OptionOrigin.CLUSTER, false),
                        new PlannedOption(
                                "flush-interval", java.time.Duration.ofSeconds(1), OptionOrigin.DEFAULT, false));

        PlannedNode defaults = plan(LINEAR).node("out").orElseThrow();
        assertThat(defaults.options())
                .containsExactly(
                        new PlannedOption("limit", 20, OptionOrigin.DEFAULT, false),
                        new PlannedOption(
                                "flush-interval", java.time.Duration.ofSeconds(1), OptionOrigin.DEFAULT, false));
    }

    @Test
    void envDefaultsForMapOptionsCopyEveryEntry() {
        JobPlan plan = plan(
                job(
                        """
                env:
                  source.properties: { useSSL: "false", timeout: 5 }
                source: [{ id: s, type: fake }]
                sink: [{ id: k, type: console }]
                """));
        assertThat(plan.node("s").orElseThrow().config().nativeConfig("properties"))
                .containsExactly(Map.entry("useSSL", "false"), Map.entry("timeout", "5"));
        assertThat(plan.warnings()).isEmpty();
    }

    @Test
    void unusedEnvDefaultsAndEmptyOutputsAreWarnings() {
        JobPlan plan = plan(
                job(
                        """
                env:
                  sink: { batch-size: 10 }
                  transform.from: x
                source: [{ id: s, type: fake }]
                transform: [{ id: d, type: drop-all }]
                sink: [{ id: k, type: console }]
                """));
        assertThat(plan.warnings())
                .containsExactly(
                        "node 'd' produces no tables",
                        "env.sink.batch-size is not an option of any sink in the job",
                        "env.transform.from is not an option of any transform in the job");
    }

    @Test
    void pluginOptionsAreValidated() {
        assertThat(Errors.message(ErrorCode.OPTION_INVALID, () -> plan(LINEAR.replace("rows: 100", "rowz: 100"))))
                .isEqualTo(
                        "Option 'rowz' of node 'src' has the invalid value '100': unknown option; did you mean 'rows'?");
        assertThat(Errors.message(ErrorCode.OPTION_INVALID, () -> plan(LINEAR.replace("rows: 100", "rows: -1"))))
                .contains("'rows'", "'-1'");
        assertThat(Errors.message(
                        ErrorCode.OPTION_REQUIRED, () -> plan(LINEAR.replace("to: customer", "too: customer"))))
                .contains("'to'", "'map'");
        assertThat(Errors.thrown(ErrorCode.OPTION_REQUIRED, () -> plan(LINEAR.replace("from: name, ", "")))
                        .scope()
                        .node())
                .isEqualTo("map");
    }

    @Test
    void inputsMustNameSourcesOrTransforms() {
        String base =
                """
                source: [{ id: src, type: fake }]
                transform: [{ id: map, type: rename, from: a, to: b, inputs: %s }]
                sink: [{ id: out, type: console }, { id: out2, type: console, inputs: [map] }]
                """;
        assertThat(Errors.message(ErrorCode.INPUT_INVALID, () -> plan(job(base.formatted("[sr]")))))
                .isEqualTo("Node 'map' cannot read from 'sr': the job has no node with this id; did you mean 'src'?");
        assertThat(Errors.message(ErrorCode.INPUT_INVALID, () -> plan(job(base.formatted("[map]")))))
                .contains("a node cannot read its own output");
        assertThat(Errors.message(ErrorCode.INPUT_INVALID, () -> plan(job(base.formatted("[src, src]")))))
                .contains("listed twice");
        assertThat(Errors.message(ErrorCode.INPUT_INVALID, () -> plan(job(base.formatted("[out]")))))
                .contains("'out' is a sink and produces no data");
    }

    @Test
    void cyclesAreReportedAsAPath() {
        String yaml = job(
                """
                source: [{ id: src, type: fake }]
                transform:
                  - { id: a, type: rename, from: x, to: y, inputs: [src, c] }
                  - { id: b, type: rename, from: x, to: y, inputs: [a] }
                  - { id: c, type: rename, from: x, to: y, inputs: [b] }
                sink: [{ id: out, type: console, inputs: [c] }]
                """);
        assertThat(Errors.message(ErrorCode.DAG_CYCLE, () -> plan(yaml)))
                .isEqualTo("The job contains a cycle: a -> b -> c -> a");
    }

    @Test
    void everyNodeMustLeadToASink() {
        String yaml = job(
                """
                source: [{ id: a, type: fake }, { id: b, type: fake }]
                sink: [{ id: out, type: console }]
                """);
        PipeForgeException error = Errors.thrown(ErrorCode.NODE_DISCONNECTED, () -> plan(yaml));
        assertThat(error.localizedMessage("en-US")).isEqualTo("The output of node 'a' does not reach any sink");
        assertThat(error.scope().node()).isEqualTo("a");
    }

    @Test
    void schemasOfSeveralInputsAreMerged() {
        JobPlan plan = plan(
                job(
                        """
                source: [{ id: a, type: fake }, { id: b, type: events }, { id: c, type: fake, table: demo.users }]
                sink: [{ id: out, type: console, inputs: [a, b, c] }]
                """));
        PlannedNode out = plan.node("out").orElseThrow();
        assertThat(out.inputTables()).extracting(t -> t.id().toString()).containsExactly("demo.orders", "demo.users");
        CatalogTable orders = out.inputTables().get(0);
        assertThat(orders.columns())
                .extracting(Column::name, Column::type, Column::comment)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(
                                "id", DataTypes.INT64().notNull(), null),
                        org.assertj.core.groups.Tuple.tuple("name", DataTypes.STRING(40), "customer name"),
                        org.assertj.core.groups.Tuple.tuple("amount", DataTypes.DECIMAL(10, 2), null),
                        org.assertj.core.groups.Tuple.tuple("created_at", DataTypes.TIMESTAMP(3), null),
                        org.assertj.core.groups.Tuple.tuple("channel", DataTypes.STRING(), null));
        assertThat(orders.columns())
                .as("every column the merge changed says where it came from")
                .extracting(c -> c.options().get(SchemaMerger.MERGED_FROM))
                .containsExactly(
                        "a: INT64 NOT NULL; b: INT32 NOT NULL",
                        "a: STRING(20); b: STRING(40)",
                        "a: DECIMAL(10, 2); b: none",
                        "a: TIMESTAMP(3); b: none",
                        "a: none; b: STRING");
        assertThat(out.inputTables().get(1).columns())
                .as("a table of one input is not merged")
                .allSatisfy(c -> assertThat(c.options()).doesNotContainKey(SchemaMerger.MERGED_FROM));
        assertThat(orders.primaryKey()).isEmpty();
        assertThat(plan.mode()).isEqualTo(JobMode.STREAMING);
    }

    @Test
    void incompatibleSchemasNameBothInputs() {
        String yaml = job(
                """
                source: [{ id: a, type: fake }, { id: b, type: clicks }]
                sink: [{ id: out, type: console, inputs: [a, b] }]
                """);
        assertThat(Errors.message(ErrorCode.SCHEMA_INCOMPATIBLE, () -> plan(yaml)))
                .isEqualTo("Node 'out' cannot accept the schema produced by 'a, b': column 'id' of table demo.orders"
                        + " is INT64 NOT NULL in 'a' and STRING in 'b': the types cannot be merged; convert one of"
                        + " them, or set env schema.merge-conflict: to-string to merge them as STRING");
    }

    @Test
    void mergeConflictToStringMergesWhatDoesNotMergeAsAStringWithAWarning() {
        JobPlan plan = plan(
                job(
                        """
                env: { schema: { merge-conflict: to-string } }
                source: [{ id: a, type: fake }, { id: b, type: clicks }]
                sink: [{ id: out, type: console, inputs: [a, b] }]
                """));
        Column id =
                plan.node("out").orElseThrow().inputTables().get(0).column("id").orElseThrow();
        assertThat(id.type()).isEqualTo(DataTypes.STRING());
        assertThat(id.options()).containsEntry(SchemaMerger.MERGED_FROM, "a: INT64 NOT NULL; b: STRING");
        assertThat(plan.warnings())
                .containsExactly("node 'out' merges column 'id' of table demo.orders is INT64 NOT NULL in 'a' and"
                        + " STRING in 'b' as STRING: the types cannot be merged");
    }

    @Test
    void timestampsWithAndWithoutTimeZoneNeverMerge() {
        DataType local = DataTypes.TIMESTAMP(3);
        DataType zoned = DataTypes.TIMESTAMP_LTZ(3);
        assertThatThrownBy(() -> SchemaMerger.mergeTypes(local, zoned))
                .isInstanceOfSatisfying(SchemaMerger.Unmergeable.class, e -> assertThat(e.convertible)
                        .isFalse())
                .hasMessageContaining("convert one of them explicitly");
        Map<String, List<CatalogTable>> inputs = new java.util.LinkedHashMap<>();
        inputs.put("a", List.of(CatalogTable.of(ORDERS, List.of(Column.of("at", local)))));
        inputs.put("b", List.of(CatalogTable.of(ORDERS, List.of(Column.of("at", zoned)))));
        assertThat(Errors.message(
                        ErrorCode.SCHEMA_INCOMPATIBLE,
                        () -> SchemaMerger.merge("out", inputs, MergeConflict.TO_STRING, new java.util.ArrayList<>())))
                .as("not even with to-string")
                .contains("TIMESTAMP and TIMESTAMP_LTZ mean different things")
                .doesNotContain("to-string");
        Map<String, List<CatalogTable>> wide = new java.util.LinkedHashMap<>();
        wide.put("a", List.of(CatalogTable.of(ORDERS, List.of(Column.of("n", DataTypes.DECIMAL(38, 0))))));
        wide.put("b", List.of(CatalogTable.of(ORDERS, List.of(Column.of("n", DataTypes.DECIMAL(10, 10))))));
        List<String> warnings = new java.util.ArrayList<>();
        assertThat(SchemaMerger.merge("out", wide, MergeConflict.TO_STRING, warnings)
                        .get(0)
                        .column("n")
                        .orElseThrow()
                        .type())
                .as("a decimal of more than 38 digits becomes a string")
                .isEqualTo(DataTypes.STRING());
        assertThat(warnings)
                .singleElement(org.assertj.core.api.InstanceOfAssertFactories.STRING)
                .contains("48 digits");
    }

    @Test
    void threeInputsRecordEveryInputOfAColumn() {
        Map<String, List<CatalogTable>> inputs = new java.util.LinkedHashMap<>();
        inputs.put(
                "a",
                List.of(CatalogTable.of(
                        ORDERS, List.of(Column.of("v", DataTypes.INT32().notNull())))));
        inputs.put(
                "b",
                List.of(CatalogTable.of(
                        ORDERS, List.of(Column.of("v", DataTypes.INT32().notNull())))));
        inputs.put("c", List.of(CatalogTable.of(ORDERS, List.of(Column.of("v", DataTypes.DECIMAL(12, 2))))));
        Column merged = SchemaMerger.merge("out", inputs).get(0).column("v").orElseThrow();
        assertThat(merged.type()).isEqualTo(DataTypes.DECIMAL(12, 2));
        assertThat(merged.options())
                .containsEntry(SchemaMerger.MERGED_FROM, "a: INT32 NOT NULL; b: INT32 NOT NULL; c: DECIMAL(12, 2)");
        Map<String, List<CatalogTable>> same = new java.util.LinkedHashMap<>();
        same.put("a", inputs.get("a"));
        same.put("b", inputs.get("b"));
        assertThat(SchemaMerger.merge("out", same)
                        .get(0)
                        .column("v")
                        .orElseThrow()
                        .options())
                .as("nothing changed, nothing recorded")
                .isEmpty();
    }

    @Test
    void sinksCheckWhatTheyReceive() {
        String yaml = job(
                """
                source: [{ id: a, type: events }]
                sink: [{ id: out, type: keyed }]
                """);
        assertThat(Errors.message(ErrorCode.UPSERT_REQUIRES_PK, () -> plan(yaml)))
                .contains("'out'", "demo.orders");
        assertThat(plan(job("source: [{ id: a, type: fake }]\nsink: [{ id: out, type: keyed }]"))
                        .nodes())
                .hasSize(2);
    }

    @Test
    void theModeIsDerivedOrChecked() {
        String streaming =
                job("env: { mode: batch }\nsource: [{ id: a, type: events }]\nsink: [{ id: k, type: console }]");
        PipeForgeException error = Errors.thrown(ErrorCode.BOUNDEDNESS_MISMATCH, () -> plan(streaming));
        assertThat(error.localizedMessage("en-US"))
                .isEqualTo("The job runs in batch mode, but source 'a' is unbounded");
        assertThat(error.scope().node()).isEqualTo("a");

        JobPlan written = plan(
                job("env: { mode: streaming }\nsource: [{ id: a, type: fake }]\nsink: [{ id: k, type: console }]"));
        assertThat(written.mode()).isEqualTo(JobMode.STREAMING);
        assertThat(written.modeDerived()).isFalse();

        JobPlan fromCluster = TestComponents.plan(
                job("source: [{ id: a, type: fake }]\nsink: [{ id: k, type: console }]"),
                ReadonlyConfig.of(Map.of("mode", "streaming", "parallelism", 3)));
        assertThat(fromCluster.mode()).isEqualTo(JobMode.STREAMING);
        assertThat(fromCluster.parallelism()).isEqualTo(3);
    }

    @Test
    void exactlyOnceNeedsCommittingOrIdempotentSinks() {
        String template =
                job("env: { delivery: exactly-once }\nsource: [{ id: a, type: fake }]\nsink: [{ id: k, type: %s }]");
        assertThat(Errors.message(ErrorCode.DELIVERY_UNSUPPORTED, () -> plan(template.formatted("console"))))
                .isEqualTo("Exactly-once delivery is required, but sink 'k' only supports at-least-once");
        assertThat(plan(template.formatted("committed")).delivery()).isEqualTo(Delivery.EXACTLY_ONCE);
        assertThat(plan(template.formatted("keyed")).delivery()).isEqualTo(Delivery.EXACTLY_ONCE);
    }

    @Test
    void warnsAboutSinksThatWriteRowsAgainAfterAFailure() {
        String again = "rows written since the last checkpoint (up to 5m) may be written again after a failure: ";
        assertThat(plan(job("source: [{ id: a, type: resumable }]\nsink: [{ id: k, type: tracked }]"))
                        .warnings())
                .as("auto keeps progress where it can; the task logs it when it cannot")
                .isEmpty();
        assertThat(plan(job("source: [{ id: a, type: resumable }]\nsink: [{ id: k, type: tracked, progress: on }]"))
                        .warnings())
                .isEmpty();
        assertThat(plan(job("source: [{ id: a, type: resumable }]\nsink: [{ id: k, type: tracked, progress: off }]"))
                        .warnings())
                .containsExactly(again + "node 'k' keeps no progress with its options");
        assertThat(plan(job("env: { checkpoint: { enabled: false } }\nsource: [{ id: a, type: resumable }]\n"
                                + "sink: [{ id: k, type: tracked, progress: off }]"))
                        .warnings())
                .as("without checkpoints a failure does not resume")
                .isEmpty();
        assertThat(plan(job("env: { checkpoint: { interval: 90s } }\nsource: [{ id: a, type: resumable }]\n"
                                + "sink: [{ id: k, type: tracked, progress: off }]"))
                        .warnings())
                .singleElement(org.assertj.core.api.InstanceOfAssertFactories.STRING)
                .startsWith("rows written since the last checkpoint (up to 1m30s)");

        assertThat(plan(job("source: [{ id: a, type: fake }]\nsink: [{ id: k, type: tracked }]"))
                        .warnings())
                .containsExactly(again + "node 'k' keeps progress, but source 'a' cannot resume its splits from it");
        String apart = again + "node 'k' keeps progress only in one task with its source, with the same parallelism"
                + " and no other node between them reading from several inputs or sharing an input";
        assertThat(plan(job("source: [{ id: a, type: resumable }]\nsink: [{ id: k, type: tracked, parallelism: 3 }]"))
                        .warnings())
                .containsExactly(apart);
        assertThat(plan(job("source: [{ id: a, type: resumable }]\n"
                                + "sink: [{ id: k, type: tracked }, { id: c, type: console, inputs: [a] }]"))
                        .warnings())
                .as("the source feeds two sinks, so it runs in a task of its own")
                .containsExactly(apart);
        assertThat(plan(job("source: [{ id: a, type: resumable }]\n"
                                + "transform: [{ id: m, type: rename, from: name, to: customer }]\n"
                                + "sink: [{ id: k, type: tracked }]"))
                        .warnings())
                .as("a chain of transforms between them")
                .isEmpty();

        assertThat(plan(job("source: [{ id: a, type: fake }]\nsink: [{ id: k, type: console }]"))
                        .warnings())
                .as("a sink that cannot keep progress is at least once anyway")
                .isEmpty();
        assertThat(plan(job("source: [{ id: a, type: fake }]\nsink: [{ id: k, type: late }]"))
                        .warnings())
                .as("an at-least-once sink is not asked for its committer")
                .isEmpty();
        assertThat(Planner.duration(java.time.Duration.ofSeconds(3725))).isEqualTo("1h2m5s");
        assertThat(Planner.duration(java.time.Duration.ofMillis(250))).isEqualTo("250ms");
    }

    /** A job: source {@code a} (fake) or {@code e} (events), sink {@code k} with the given input. */
    private static String edge(String source, String input, int parallelism) {
        return job("env: { parallelism: 4 }\nsource: [{ id: a, type: fake }, { id: e, type: events }]\n"
                + "sink: [{ id: k, type: console, parallelism: " + parallelism + ", inputs: [" + input + "] }, "
                + "{ id: u, type: console, inputs: [" + (source.equals("a") ? "e" : "a") + "] }]");
    }

    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> partitionedEdges() {
        return java.util.stream.Stream.of(
                // source, input, sink parallelism, partitioning, specified
                org.junit.jupiter.params.provider.Arguments.of("a", "a", 4, "forward", false),
                org.junit.jupiter.params.provider.Arguments.of("a", "a", 2, "rebalance", false),
                org.junit.jupiter.params.provider.Arguments.of("e", "e", 4, "hash", false),
                org.junit.jupiter.params.provider.Arguments.of("e", "e", 1, "rebalance", false),
                org.junit.jupiter.params.provider.Arguments.of(
                        "a", "{ from: a, partition: forward }", 4, "forward", true),
                org.junit.jupiter.params.provider.Arguments.of(
                        "a", "{ from: a, partition: rebalance }", 4, "rebalance", true),
                org.junit.jupiter.params.provider.Arguments.of(
                        "a", "{ from: a, partition: \"hash(name, id)\" }", 2, "hash(name, id)", true),
                org.junit.jupiter.params.provider.Arguments.of("a", "{ from: a, partition: hash }", 4, "hash", true),
                org.junit.jupiter.params.provider.Arguments.of("a", "{ from: a, partition: table }", 4, "table", true),
                org.junit.jupiter.params.provider.Arguments.of(
                        "a", "{ from: a, partition: broadcast }", 1, "broadcast", true),
                org.junit.jupiter.params.provider.Arguments.of(
                        "e", "{ from: e, partition: \"hash(id)\" }", 4, "hash(id)", true));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("partitionedEdges")
    void edgesTakeTheWrittenPartitioningOrTheRules(
            String source, String input, int parallelism, String partitioning, boolean specified) {
        JobPlan plan = plan(edge(source, input, parallelism));
        Edges.Link link = Edges.of(plan.nodes()).stream()
                .filter(l -> l.to().equals("k"))
                .findFirst()
                .orElseThrow();
        assertThat(link.from()).isEqualTo(source);
        assertThat(link.partition()).hasToString(partitioning);
        assertThat(link.specified()).isEqualTo(specified);
    }

    @Test
    void writtenPartitioningsAreChecked() {
        assertThat(Errors.message(ErrorCode.INPUT_INVALID, () -> plan(edge("a", "{ from: a, partition: forward }", 2))))
                .isEqualTo("Node 'k' cannot read from 'a': forward needs the same parallelism on both sides, but"
                        + " 'a' has 4 and 'k' has 2; use rebalance, hash or table");
        assertThat(Errors.message(
                        ErrorCode.INPUT_INVALID, () -> plan(edge("a", "{ from: a, partition: \"hash(nme)\" }", 4))))
                .isEqualTo("Node 'k' cannot read from 'a': the hash key 'nme' is not a column of demo.orders;"
                        + " did you mean 'name'?");
        assertThat(
                        Errors.message(
                                ErrorCode.INPUT_INVALID,
                                () -> plan(
                                        job(
                                                "source: [{ id: a, type: fake }, { id: c, type: clicks }]\n"
                                                        + "sink: [{ id: k, type: console, inputs: [a, { from: c, partition: \"hash(name)\" }] }]"))))
                .as("the key must be in every table of the input")
                .contains("the hash key 'name' is not a column of demo.orders");
    }

    @Test
    void warnsAboutPartitioningsThatChangeWhatASinkWrites() {
        assertThat(plan(edge("a", "{ from: a, partition: broadcast }", 3)).warnings())
                .containsExactly("node 'k' receives every row of 'a' in each of its 3 instances (broadcast), so it"
                        + " writes each row 3 times");
        assertThat(plan(edge("a", "{ from: a, partition: broadcast }", 1)).warnings())
                .as("one instance writes every row once")
                .isEmpty();
        assertThat(plan(edge("e", "{ from: e, partition: rebalance }", 4)).warnings())
                .containsExactly("node 'k' may write the changes of one key out of order: its input from 'e' may"
                        + " contain updates or deletes and is partitioned by rebalance instead of hash");
        assertThat(plan(edge("e", "{ from: e, partition: \"hash(name)\" }", 4)).warnings())
                .as("any hash keeps the changes of a key in one writer")
                .isEmpty();
        assertThat(plan(edge("a", "{ from: a, partition: rebalance }", 4)).warnings())
                .as("a bounded input has no changes")
                .isEmpty();
    }

    @Test
    void chainFalseKeepsANodeOutOfTheTaskOfItsSource() {
        String apart = "rows written since the last checkpoint (up to 5m) may be written again after a failure:"
                + " node 'k' keeps progress only in one task with its source, with the same parallelism"
                + " and no other node between them reading from several inputs or sharing an input";
        assertThat(plan(job("source: [{ id: a, type: resumable }]\nsink: [{ id: k, type: tracked, chain: false }]"))
                        .warnings())
                .containsExactly(apart);
        assertThat(plan(job("source: [{ id: a, type: resumable, chain: false }]\nsink: [{ id: k, type: tracked }]"))
                        .warnings())
                .containsExactly(apart);
        assertThat(plan(job("source: [{ id: a, type: resumable }]\n"
                                + "sink: [{ id: k, type: tracked, inputs: [{ from: a, partition: rebalance }] }]"))
                        .warnings())
                .as("rebalance sends the rows to other tasks")
                .containsExactly(apart);
        assertThat(plan(job("source: [{ id: a, type: resumable }]\n"
                                + "sink: [{ id: k, type: tracked, inputs: [{ from: a, partition: forward }] }]"))
                        .warnings())
                .isEmpty();
        JobPlan plan = plan(job("source: [{ id: a, type: fake }]\nsink: [{ id: k, type: console, chain: false }]"));
        assertThat(plan.node("k").orElseThrow().chain()).isFalse();
        assertThat(plan.node("a").orElseThrow().chain()).isTrue();
    }

    @Test
    void readsTheDirtyDataPolicy() {
        String nodes = "source: [{ id: a, type: fake }]\nsink: [{ id: k, type: console }]";
        assertThat(plan(job(nodes)).dirty()).isEqualTo(org.devlive.pipeforge.core.dirty.DirtyPolicy.FAIL);

        JobPlan skip = plan(job("env: { dirty: { policy: skip, max-rows: 100 } }\n" + nodes));
        assertThat(skip.dirty().skips()).isTrue();
        assertThat(skip.dirty().maxRows()).isEqualTo(100);
        assertThat(skip.dirty().exceeded(100)).isFalse();
        assertThat(skip.dirty().exceeded(101)).isTrue();
        assertThat(skip.warnings()).isEmpty();
        assertThat(plan(job("env: { dirty: { policy: skip } }\n" + nodes))
                        .dirty()
                        .exceeded(Long.MAX_VALUE))
                .as("no limit")
                .isFalse();

        JobPlan pointless = plan(job("env: { dirty: { max-rows: 5 } }\n" + nodes));
        assertThat(pointless.dirty().skips()).isFalse();
        assertThat(pointless.warnings())
                .containsExactly(
                        "env.dirty.max-rows has no effect with dirty.policy fail: the first bad row fails the job");

        assertThat(Errors.message(
                        ErrorCode.OPTION_INVALID, () -> plan(job("env: { dirty: { policy: route } }\n" + nodes))))
                .contains("dirty.policy");
        assertThat(Errors.message(
                        ErrorCode.OPTION_INVALID,
                        () -> plan(job("env: { dirty: { policy: skip, max-rows: -1 } }\n" + nodes))))
                .contains("dirty.max-rows");
    }

    @Test
    void readsTheRateLimit() {
        String nodes = "source: [{ id: a, type: fake }]\nsink: [{ id: k, type: console }]";
        assertThat(plan(job(nodes)).limit()).isEqualTo(RateLimit.NONE);
        assertThat(plan(job(nodes)).limit().limited()).isFalse();
        JobPlan limited = plan(job("env: { limit: { rows-per-second: 5000, bytes-per-second: 1048576 } }\n" + nodes));
        assertThat(limited.limit()).isEqualTo(new RateLimit(5000, 1048576));
        assertThat(limited.limit().limited()).isTrue();
        assertThat(Errors.message(
                        ErrorCode.OPTION_INVALID, () -> plan(job("env: { limit: { rows-per-second: 0 } }\n" + nodes))))
                .contains("limit.rows-per-second");
    }

    @Test
    void aBoundedRunTakesALastCheckpointUnlessTheJobSaysOtherwise() {
        String nodes = "source: [{ id: a, type: fake }]\nsink: [{ id: k, type: console }]";
        assertThat(plan(job(nodes)).checkpoint().onFinish()).isTrue();
        assertThat(plan(job("env: { checkpoint: { on-finish: false } }\n" + nodes))
                        .checkpoint()
                        .onFinish())
                .isFalse();
    }

    @Test
    void readsTheTimeoutsOfRuns() {
        String nodes = "source: [{ id: a, type: fake }]\nsink: [{ id: k, type: console }]";
        assertThat(plan(job(nodes)).timeout()).isEqualTo(TimeoutSettings.NONE);

        JobPlan plan = plan(job("env: { timeout: { run: 2h, queue: 10m, action: savepoint } }\n" + nodes));
        assertThat(plan.timeout())
                .isEqualTo(new TimeoutSettings(
                        java.time.Duration.ofHours(2),
                        java.time.Duration.ofMinutes(10),
                        TimeoutSettings.Action.SAVEPOINT));
        assertThat(plan.warnings()).isEmpty();

        assertThat(plan(job("env: { timeout: { run: 2h, action: savepoint }, checkpoint: { enabled: false } }\n"
                                + nodes))
                        .warnings())
                .anyMatch(w -> w.contains("savepoint needs checkpoints"));
        assertThat(plan(job("env: { timeout: { action: savepoint } }\n" + nodes))
                        .warnings())
                .anyMatch(w -> w.contains("no effect without env.timeout.run"));
        assertThat(Errors.message(ErrorCode.OPTION_INVALID, () -> plan(job("env: { timeout: { run: 0s } }\n" + nodes))))
                .contains("timeout.run");
        assertThat(Errors.message(
                        ErrorCode.OPTION_INVALID, () -> plan(job("env: { timeout: { action: pause } }\n" + nodes))))
                .contains("timeout.action");
    }

    @Test
    void readsTheRetriesOfRuns() {
        String nodes = "source: [{ id: a, type: fake }]\nsink: [{ id: k, type: console }]";
        assertThat(plan(job(nodes)).retry()).isEqualTo(RetrySettings.NONE);

        RetrySettings retry = plan(job("env: { retry: { attempts: 3, backoff: { initial: 10s, max: 1m, multiplier: 3 },"
                        + " on: [CONN, PF-SINK-0001, TRANSIENT], resume: checkpoint, within: 6h } }\n"
                        + nodes))
                .retry();
        assertThat(retry.attempts()).isEqualTo(3);
        assertThat(retry.on()).containsExactly("CONN", "PF-SINK-0001", "TRANSIENT");
        assertThat(retry.resume()).isEqualTo(RetrySettings.Resume.CHECKPOINT);
        assertThat(retry.within()).isEqualTo(java.time.Duration.ofHours(6));
        assertThat(retry.backoff(1)).isEqualTo(java.time.Duration.ofSeconds(10));
        assertThat(retry.backoff(2)).isEqualTo(java.time.Duration.ofSeconds(30));
        assertThat(retry.backoff(3)).as("at most the maximum").isEqualTo(java.time.Duration.ofMinutes(1));

        assertThat(Errors.message(
                        ErrorCode.OPTION_INVALID, () -> plan(job("env: { retry: { on: [NETWORK] } }\n" + nodes))))
                .contains("retry.on")
                .contains("NETWORK");
        assertThat(Errors.message(
                        ErrorCode.OPTION_INVALID,
                        () -> plan(job("env: { retry: { backoff: { initial: 5m, max: 1m } } }\n" + nodes))))
                .contains("retry.backoff.max");
        assertThat(Errors.message(
                        ErrorCode.OPTION_INVALID, () -> plan(job("env: { retry: { resume: sometimes } }\n" + nodes))))
                .contains("retry.resume");
    }

    @Test
    void readsTheRestartStrategy() {
        String nodes = "source: [{ id: a, type: fake }]\nsink: [{ id: k, type: console }]";
        assertThat(plan(job(nodes)).restart()).isEqualTo(RestartSettings.DEFAULTS);

        JobPlan backoff =
                plan(job("env: { restart: { strategy: exponential-backoff, initial: 10s, max: 5m, multiplier: 1.5 } }\n"
                        + nodes));
        assertThat(backoff.restart().strategy()).isEqualTo(RestartSettings.Strategy.EXPONENTIAL_BACKOFF);
        assertThat(backoff.restart().initial()).isEqualTo(java.time.Duration.ofSeconds(10));
        assertThat(backoff.restart().max()).isEqualTo(java.time.Duration.ofMinutes(5));
        assertThat(backoff.restart().multiplier()).isEqualTo(1.5);
        assertThat(backoff.warnings()).isEmpty();

        JobPlan rate = plan(job(
                "env: { restart: { strategy: failure-rate, max-failures: 5, interval: 10m, attempts: 2 } }\n" + nodes));
        assertThat(rate.restart().maxFailures()).isEqualTo(5);
        assertThat(rate.restart().interval()).isEqualTo(java.time.Duration.ofMinutes(10));
        assertThat(rate.warnings())
                .containsExactly("env.restart.attempts has no effect with restart.strategy failure-rate");

        assertThat(plan(job("env: { restart: { strategy: none, delay: 1s } }\n" + nodes))
                        .warnings())
                .containsExactly("env.restart.delay has no effect with restart.strategy none");

        assertThat(Errors.message(
                        ErrorCode.OPTION_INVALID, () -> plan(job("env: { restart: { strategy: forever } }\n" + nodes))))
                .contains("restart.strategy");
        assertThat(Errors.message(
                        ErrorCode.OPTION_INVALID, () -> plan(job("env: { restart: { attempts: -1 } }\n" + nodes))))
                .contains("restart.attempts");
        assertThat(Errors.message(
                        ErrorCode.OPTION_INVALID, () -> plan(job("env: { restart: { multiplier: 0.5 } }\n" + nodes))))
                .contains("restart.multiplier");
        assertThat(Errors.message(
                        ErrorCode.OPTION_INVALID, () -> plan(job("env: { restart: { initial: 0s } }\n" + nodes))))
                .contains("restart.initial");
        assertThat(Errors.message(
                        ErrorCode.OPTION_INVALID,
                        () -> plan(job("env: { restart: { initial: 10m, max: 1m } }\n" + nodes))))
                .contains("restart.max")
                .contains("shorter than restart.initial");
    }

    @Test
    void componentProblemsKeepTheirCodes() {
        assertThat(Errors.thrown(ErrorCode.PLUGIN_NOT_FOUND, () -> plan(LINEAR.replace("type: console", "type: kafka")))
                        .scope()
                        .node())
                .isEqualTo("out");
        assertThat(Errors.message(
                        ErrorCode.PLUGIN_NOT_FOUND, () -> plan(LINEAR.replace("type: console", "type: kafka"))))
                .contains("kafka");
        assertThat(Errors.message(
                        ErrorCode.PLUGIN_NOT_FOUND,
                        () -> plan(LINEAR.replace("type: console,", "type: console, plugin: other,"))))
                .contains("other");
        String broken = job(
                "source: [{ id: a, type: fake }]\ntransform: [{ id: t, type: broken }]\nsink: [{ id: k, type: console }]");
        assertThat(Errors.message(ErrorCode.PLUGIN_CALL_FAILED, () -> plan(broken)))
                .contains("derive the tables of t", "IllegalStateException: cannot derive");
    }

    @Test
    void componentsTypeCheckExpressionsWhilePlanning() {
        JobPlan plan = plan(
                job(
                        """
                source:
                  - { id: src, type: fake }
                transform:
                  - { id: calc, type: compute, expr: "amount * 2", to: doubled }
                sink:
                  - { id: out, type: console }
                """));
        Column doubled = plan.node("calc")
                .orElseThrow()
                .outputTables()
                .get(0)
                .column("doubled")
                .orElseThrow();
        assertThat(doubled.type()).isEqualTo(DataTypes.DECIMAL(21, 2));
    }

    @Test
    void anInvalidExpressionFailsPlanningAtItsNode() {
        PipeForgeException error = Errors.thrown(
                ErrorCode.EXPRESSION_INVALID,
                () -> plan(
                        job(
                                """
                source:
                  - { id: src, type: fake }
                transform:
                  - { id: calc, type: compute, expr: "UPPR(name)", to: loud }
                sink:
                  - { id: out, type: console }
                """)));
        assertThat(error.scope().node()).isEqualTo("calc");
        assertThat(error.params()).containsEntry("line", 1).containsEntry("column", 1);
    }

    @Test
    void passesListsOfObjectsToComponents() {
        JobPlan plan = plan(
                job(
                        """
                source:
                  - { id: src, type: fake }
                transform:
                  - id: calc
                    type: compute
                    expr: "1"
                    to: one
                    notes:
                      - { by: "${var:who}", level: 2 }
                      - { by: ops }
                sink:
                  - { id: out, type: console }
                env:
                  variables: { who: dev }
                """));
        assertThat(plan.node("calc").orElseThrow().config().get(TestComponents.NOTES))
                .containsExactly(Map.of("by", "dev", "level", "2"), Map.of("by", "ops"));

        String message = Errors.message(
                ErrorCode.OPTION_INVALID,
                () -> plan(
                        job(
                                """
                source:
                  - { id: src, type: fake }
                transform:
                  - { id: calc, type: compute, expr: "1", to: one, notes: [plain] }
                sink:
                  - { id: out, type: console }
                """)));
        assertThat(message).contains("notes", "expected a list of objects");
    }
}
