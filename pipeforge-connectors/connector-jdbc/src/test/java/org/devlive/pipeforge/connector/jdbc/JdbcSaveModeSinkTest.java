/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.devlive.pipeforge.api.capability.SupportsSaveMode;
import org.devlive.pipeforge.api.sink.SinkContext;
import org.devlive.pipeforge.core.plan.JobPlan;
import org.devlive.pipeforge.testkit.TestJob;
import org.devlive.pipeforge.testkit.connector.Datasets;
import org.devlive.pipeforge.testkit.connector.TestkitConnectors;
import org.devlive.pipeforge.testkit.data.TestData;
import org.devlive.pipeforge.testkit.data.TestTable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The statements the JDBC sink with save modes plans, over H2 with the ANSI dialect. */
class JdbcSaveModeSinkTest {

    private final H2 h2 = new H2("save-modes");
    private final TestTable table = TestData.rows("save-modes", TestData.wideTable(), 3, 1);
    private String in;

    @BeforeEach
    void dropTheTarget() throws Exception {
        h2.drop(table.table().id());
        in = Datasets.input(table);
    }

    @AfterEach
    void release() throws Exception {
        Datasets.release(in);
        h2.drop(table.table().id());
    }

    JobPlan plan(Map<String, Object> extra) {
        Map<String, Object> options = new HashMap<>(h2.options(table.table().id()));
        options.putAll(extra);
        return TestJob.named("save-modes")
                .source(TestkitConnectors.rows(), Map.of("dataset", in))
                .sink(new TestFactories.SavingSink(), options)
                .plan();
    }

    static SupportsSaveMode.Plan saveMode(JobPlan plan) {
        return plan.node("out").orElseThrow().saveModes().get(0);
    }

    @Test
    void createsAMissingTableWithTheAnsiTypesKeyAndNotNull() {
        SupportsSaveMode.Plan plan = saveMode(plan(Map.of()));
        assertThat(plan.exists()).isFalse();
        assertThat(plan.statements()).singleElement().satisfies(s -> assertThat(s.text())
                .isEqualTo("CREATE TABLE \"testkit\".\"items\" (\n"
                        + "  \"id\" BIGINT NOT NULL,\n"
                        + "  \"name\" CLOB,\n"
                        + "  \"amount\" DECIMAL(12, 2),\n"
                        + "  \"created_at\" TIMESTAMP(3),\n"
                        + "  \"active\" BOOLEAN,\n"
                        + "  PRIMARY KEY (\"id\")\n"
                        + ")"));
    }

    @Test
    void aMissingTableIsNoProblemWhileItWillBeCreated() {
        assertThatThrownBy(() -> plan(Map.of("save-mode", "IGNORE"))).hasMessageContaining("PF-META-0001");
        assertThat(saveMode(plan(Map.of("save-mode", "RECREATE"))).statements())
                .as("nothing to drop")
                .extracting(SupportsSaveMode.Statement::action)
                .containsExactly(SupportsSaveMode.Action.CREATE);
    }

    @Test
    void aTemplateReplacesTheDialectsStatement() {
        SupportsSaveMode.Plan plan = saveMode(plan(Map.of(
                "ddl-template", "CREATE TABLE ${table} (${columns}, ${primaryKey}) -- ${comment} $${var:kept}")));
        assertThat(plan.statements().get(0).text())
                .startsWith("CREATE TABLE \"testkit\".\"items\" (\"id\" BIGINT NOT NULL,\n  \"name\" CLOB,")
                .endsWith("\"active\" BOOLEAN, PRIMARY KEY (\"id\")) -- '' ${var:kept}");
        assertThatThrownBy(() -> plan(Map.of("ddl-template", "CREATE TABLE ${table} (id INT)")))
                .hasMessageContaining("PF-CONF-0002")
                .hasMessageContaining("it has no ${columns}");
    }

    @Test
    void theAnsiDialectTakesNoTableOptions() {
        assertThatThrownBy(() -> plan(Map.of("create-table-options", Map.of("engine", "InnoDB"))))
                .hasMessageContaining("PF-CONF-0002")
                .hasMessageContaining("takes no table options");
    }

    @Test
    void typeHintsChooseTheColumnTypesAndWhatDoesNotFitIsAWarning() {
        JobPlan plan = plan(Map.of(
                "type.lossy",
                "warn",
                "type-hints.rules",
                List.of(Map.of("logical", "DECIMAL(12,2)", "native", "DECIMAL(5,1)"))));
        assertThat(saveMode(plan).statements().get(0).text()).contains("\"amount\" DECIMAL(5, 1)");
        assertThat(saveMode(plan).warnings()).singleElement().asString().contains("amount");
        assertThat(plan.warnings()).anyMatch(w -> w.startsWith("node 'out', table testkit.items: "));
    }

    @Test
    void truncatesAnExistingTableAndRefusesOneWithRowsWhenAsked() throws Exception {
        h2.create(table.table(), table.rows());
        assertThat(saveMode(plan(Map.of())).statements()).isEmpty();
        assertThat(saveMode(plan(Map.of("data-save-mode", "TRUNCATE"))).statements())
                .extracting(SupportsSaveMode.Statement::text)
                .containsExactly("TRUNCATE TABLE \"testkit\".\"items\"");
        assertThat(saveMode(plan(Map.of("save-mode", "RECREATE"))).statements())
                .extracting(SupportsSaveMode.Statement::action)
                .containsExactly(SupportsSaveMode.Action.DROP, SupportsSaveMode.Action.CREATE);
        assertThatThrownBy(() -> plan(Map.of("data-save-mode", "ERROR_IF_NOT_EMPTY")))
                .hasMessageContaining("PF-META-0004");
        assertThatThrownBy(() -> plan(Map.of("save-mode", "ERROR_IF_EXISTS"))).hasMessageContaining("PF-META-0003");
    }

    @Test
    void aTableCreatedSincePlanningIsKeptAndAFailingStatementIsReported() throws Exception {
        JobPlan plan = plan(Map.of());
        h2.create(table.table(), table.rows());
        JdbcSaveModeSink sink = new JdbcSaveModeSink(
                JdbcSinkConfig.of(
                        org.devlive.pipeforge.api.option.ReadonlyConfig.of(
                                h2.options(table.table().id())),
                        H2.DIALECT,
                        "out"),
                H2.DIALECT,
                List.of(table.table()));
        SinkContext context = context();
        sink.applySaveMode(plan.node("out").orElseThrow().saveModes(), context);
        assertThat(h2.rows(table.table()))
                .as("the table someone created is kept")
                .hasSize(3);

        var broken = new SupportsSaveMode.Plan(
                table.table().id(),
                true,
                List.of(new SupportsSaveMode.Statement(SupportsSaveMode.Action.TRUNCATE, "TRUNCATE TABLE nowhere")),
                List.of());
        assertThatThrownBy(() -> sink.applySaveMode(List.of(broken), context))
                .hasMessageContaining("PF-META-0005")
                .hasMessageContaining("TRUNCATE TABLE nowhere");
    }

    static SinkContext context() {
        return new SinkContext() {
            @Override
            public org.devlive.pipeforge.api.factory.JobContext job() {
                throw new UnsupportedOperationException();
            }

            @Override
            public String nodeName() {
                return "out";
            }

            @Override
            public ClassLoader classLoader() {
                return JdbcSaveModeSinkTest.class.getClassLoader();
            }
        };
    }
}
