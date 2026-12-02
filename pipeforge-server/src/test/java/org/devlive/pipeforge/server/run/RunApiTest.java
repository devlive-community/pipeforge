/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.server.run;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import org.devlive.pipeforge.api.ApiVersion;
import org.devlive.pipeforge.connector.blackhole.BlackholeSinkFactory;
import org.devlive.pipeforge.connector.fake.FakeSourceFactory;
import org.devlive.pipeforge.plugin.PluginManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** The run endpoints against a master and a worker in this process. */
@SpringBootTest
@AutoConfigureMockMvc
class RunApiTest {

    @TestConfiguration
    static class Master {
        @Bean(destroyMethod = "close")
        InProcessMaster inProcessMaster(PluginManager plugins, javax.sql.DataSource metastoreDataSource) {
            return new InProcessMaster(plugins, metastoreDataSource);
        }

        @Bean(destroyMethod = "close")
        @Primary
        MasterClient testMaster(InProcessMaster master) {
            return master.client();
        }
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    InProcessMaster master;

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        Path root;
        try {
            root = Files.createTempDirectory("pipeforge-run-test");
            Path lib = Files.createDirectories(root.resolve("plugins/run-1.0.0/lib"));
            try (OutputStream out = Files.newOutputStream(lib.resolve("run.jar"));
                    JarOutputStream jar = new JarOutputStream(out, new Manifest())) {
                jar.flush();
            }
            Files.writeString(
                    lib.getParent().resolve("plugin.yaml"),
                    """
                    id: run
                    name: Run
                    version: 1.0.0
                    api-version: "%s"
                    provides:
                      - { type: source, identifier: fake, class: %s }
                      - { type: sink, identifier: blackhole, class: %s }
                      - { type: sink, identifier: down, class: %s }
                    """
                            .formatted(
                                    ApiVersion.descriptorForm(),
                                    FakeSourceFactory.class.getName(),
                                    BlackholeSinkFactory.class.getName(),
                                    DownSinkFactory.class.getName()));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        registry.add("pipeforge.plugin.paths", () -> root.resolve("plugins").toString());
        registry.add("pipeforge.plugin.cache", () -> root.resolve("cache").toString());
        registry.add("pipeforge.master.poll-interval", () -> "50ms");
        registry.add("pipeforge.master.metrics-interval", () -> "50ms");
    }

    static String job(String name, String source) {
        return job(name, source, "blackhole");
    }

    static String job(String name, String source, String sink) {
        String yaml =
                """
                version: 1
                name: %s
                source:
                  - { id: src, type: fake, %s }
                sink:
                  - { id: out, type: %s }
                """
                        .formatted(name, source, sink);
        return "{\"definition\": \""
                + yaml.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"}";
    }

    String submit(String body) throws Exception {
        String response = mvc.perform(post("/api/v1/runs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("QUEUE"))
                .andReturn()
                .getResponse()
                .getContentAsString();
        return JsonPath.read(response, "$.id");
    }

    String detail(String id) throws Exception {
        return mvc.perform(get("/api/v1/runs/" + id))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
    }

    String await(String id, String state) throws Exception {
        long deadline = System.nanoTime() + 30_000_000_000L;
        while (true) {
            String detail = detail(id);
            if (state.equals(JsonPath.read(detail, "$.run.status"))) {
                return detail;
            }
            assertThat(System.nanoTime())
                    .as("run %s reaches %s: %s", id, state, detail)
                    .isLessThan(deadline);
            Thread.sleep(20);
        }
    }

    @Test
    void submitsARunAndFollowsItToSuccess() throws Exception {
        String id = submit(job("orders", "rows: 300, rows-per-second: 600"));
        String detail = await(id, "SUCCESS");
        assertThat((String) JsonPath.read(detail, "$.run.job")).isEqualTo("orders");
        assertThat((String) JsonPath.read(detail, "$.definition")).contains("name: orders");
        assertThat((String) JsonPath.read(detail, "$.run.startedAt")).isNotNull();
        assertThat((String) JsonPath.read(detail, "$.run.endedAt")).isNotNull();
        assertThat((Object) JsonPath.read(detail, "$.run.error")).isNull();
        List<String> states = JsonPath.read(detail, "$.transitions[*].to");
        assertThat(states).startsWith("QUEUE").endsWith("SUCCESS").doesNotHaveDuplicates();
        assertThat((String) JsonPath.read(detail, "$.transitions[0].reason")).isEqualTo("submitted");
    }

    @Test
    void anInvalidJobIsRefusedWithoutARun() throws Exception {
        mvc.perform(post("/api/v1/runs").contentType(MediaType.APPLICATION_JSON).content(job("broken", "rows: -1")))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("PF-CONF-0002"));
        mvc.perform(get("/api/v1/runs").param("job", "broken"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.runs").isEmpty());
        mvc.perform(post("/api/v1/runs").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PF-CONF-0007"));
    }

    @Test
    void cancelsARunThatHasNotEnded() throws Exception {
        String id = submit(job("endless", "unbounded: true, rows-per-second: 100"));
        await(id, "RUNNING");
        mvc.perform(post("/api/v1/runs/" + id + "/cancel")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"no longer needed\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLING"));
        String detail = await(id, "CANCELLED");
        assertThat((List<String>) JsonPath.read(detail, "$.transitions[*].reason"))
                .contains("no longer needed");
        // an ended run is returned as it is
        mvc.perform(post("/api/v1/runs/" + id + "/cancel"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));
    }

    @Test
    void aCancelledRunIsRetriedByHandAsItsNextAttempt() throws Exception {
        String id = submit(job("retried", "unbounded: true, rows-per-second: 100"));
        await(id, "RUNNING");
        mvc.perform(post("/api/v1/runs/" + id + "/retry"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PF-CONF-0007"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("is RUNNING")));
        mvc.perform(post("/api/v1/runs/" + id + "/cancel")).andExpect(status().isOk());
        await(id, "CANCELLED");

        mvc.perform(post("/api/v1/runs/" + id + "/retry")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"from\": \"CHECKPOINT\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(
                        jsonPath("$.message").value(org.hamcrest.Matchers.containsString("no completed checkpoint")));
        mvc.perform(post("/api/v1/runs/" + id + "/retry")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"from\": \"SCRATCH\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("QUEUE"))
                .andExpect(jsonPath("$.attempt").value(2));
        String detail = await(id, "RUNNING");
        assertThat((List<Integer>) JsonPath.read(detail, "$.attempts[*].attempt"))
                .containsExactly(1, 2);
        assertThat((List<String>) JsonPath.read(detail, "$.attempts[*].status"))
                .containsExactly("CANCELLED", "RUNNING");
        assertThat((List<String>) JsonPath.read(detail, "$.transitions[*].reason"))
                .contains("retried by hand: attempt 2 from the start");
        assertThat((String) JsonPath.read(detail, "$.run.endedAt")).isNull();

        mvc.perform(post("/api/v1/runs/" + id + "/cancel")).andExpect(status().isOk());
        await(id, "CANCELLED");
        mvc.perform(post("/api/v1/runs/nope/retry")).andExpect(status().isNotFound());
    }

    static String checkpointed(String name) {
        String yaml =
                """
                version: 1
                name: %s
                env:
                  checkpoint: { enabled: true, interval: 1h }
                source:
                  - { id: src, type: fake, unbounded: true, rows-per-second: 200 }
                sink:
                  - { id: out, type: blackhole }
                """
                        .formatted(name);
        return "{\"definition\": \"" + yaml.replace("\"", "\\\"").replace("\n", "\\n") + "\"}";
    }

    String awaitStatus(String id, String status) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
        while (true) {
            String run = getJson("/api/v1/runs/" + id);
            if (status.equals(JsonPath.read(run, "$.run.status"))) {
                return run;
            }
            assertThat(System.nanoTime())
                    .as("run %s becomes %s: %s", id, status, run)
                    .isLessThan(deadline);
            Thread.sleep(50);
        }
    }

    @Test
    void takesSavepointsAndPausesAndResumesARun() throws Exception {
        String id = submit(checkpointed("paused"));
        awaitStatus(id, "RUNNING");
        // the source task runs before it can take part
        Thread.sleep(500);

        String savepoint = mvc.perform(post("/api/v1/runs/" + id + "/savepoint")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": \"before-upgrade\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.type").value("SAVEPOINT"))
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.name").value("before-upgrade"))
                .andExpect(jsonPath("$.attempt").value(1))
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat((List<?>) JsonPath.read(savepoint, "$.tasks")).isNotEmpty();
        assertThat((String) JsonPath.read(savepoint, "$.tasks[0].task")).startsWith(id + "/src/");

        mvc.perform(post("/api/v1/runs/" + id + "/resume"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PF-CONF-0007"));
        mvc.perform(post("/api/v1/runs/" + id + "/pause"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("PAUSING"));
        awaitStatus(id, "PAUSED");
        String checkpoints = getJson("/api/v1/runs/" + id + "/checkpoints");
        assertThat((List<String>) JsonPath.read(checkpoints, "$[*].reason")).contains("PAUSE");
        assertThat((String) JsonPath.read(checkpoints, "$[0].type")).isEqualTo("SAVEPOINT");
        assertThat((Integer) JsonPath.read(checkpoints, "$[0].id"))
                .as("newest first")
                .isGreaterThan(JsonPath.<Integer>read(savepoint, "$.id"));
        mvc.perform(post("/api/v1/runs/" + id + "/savepoint")).andExpect(status().isBadRequest());

        mvc.perform(post("/api/v1/runs/" + id + "/resume"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("QUEUE"));
        awaitStatus(id, "RUNNING");
        String schemas = getJson("/api/v1/runs/" + id + "/schemas");
        assertThat((List<String>) JsonPath.read(schemas, "$[*].node")).containsExactly("src", "out");
        assertThat((List<String>) JsonPath.read(schemas, "$[*].side")).containsExactly("SOURCE", "SINK");
        assertThat((List<Integer>) JsonPath.read(schemas, "$[*].version"))
                .as("resuming from the savepoint finds the tables as they were")
                .containsExactly(1, 1);
        assertThat((List<String>) JsonPath.read(schemas, "$[*].registeredBy")).containsOnly(id);
        assertThat((List<?>) JsonPath.read(schemas, "$[0].columns")).isNotEmpty();
        String attempts = getJson("/api/v1/runs/" + id + "/attempts");
        assertThat((List<Integer>) JsonPath.read(attempts, "$[*].attempt")).containsExactly(1);
        String detail = getJson("/api/v1/runs/" + id);
        assertThat((List<String>) JsonPath.read(detail, "$.transitions[*].to"))
                .containsSubsequence("RUNNING", "PAUSING", "PAUSED", "QUEUE", "RUNNING");

        // paused again, it goes on at another parallelism, which its definition keeps from then on
        // (the in-process cluster of this test has no data exchange to run it on: the end-to-end
        // recovery tests run a rescaled run)
        mvc.perform(post("/api/v1/runs/" + id + "/pause")).andExpect(status().isAccepted());
        awaitStatus(id, "PAUSED");
        mvc.perform(post("/api/v1/runs/" + id + "/resume")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"parallelism\": 0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PF-CONF-0007"));
        mvc.perform(post("/api/v1/runs/" + id + "/resume")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"parallelism\": 3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("QUEUE"));
        String resumed = getJson("/api/v1/runs/" + id);
        assertThat((String) JsonPath.read(resumed, "$.definition")).contains("parallelism: 3");
        assertThat((List<String>) JsonPath.read(resumed, "$.transitions[*].reason"))
                .anyMatch(reason -> reason.startsWith("resumed from ") && reason.endsWith(" at parallelism 3"));

        mvc.perform(post("/api/v1/runs/" + id + "/cancel")).andExpect(status().isOk());
        mvc.perform(get("/api/v1/runs/nobody/checkpoints")).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/runs/nobody/schemas")).andExpect(status().isNotFound());
    }

    @Test
    void aRunThatFailsKeepsItsError() throws Exception {
        String id = submit(job("down", "rows: 50", "down"));
        String detail = await(id, "FAILED");
        assertThat((String) JsonPath.read(detail, "$.run.error.code")).startsWith("PF-");
        assertThat((String) JsonPath.read(detail, "$.run.error.message")).contains("the target is down");
        assertThat((String) JsonPath.read(detail, "$.run.endedAt")).isNotNull();
    }

    @Test
    void aRunThatFailsForGoodIsRolledBackBeforeItEndsFailed() throws Exception {
        String id = submit(job("rolled", "rows: 50", "down, on-failure: rollback"));
        String detail = await(id, "FAILED");
        List<String> states = JsonPath.read(detail, "$.transitions[*].to");
        assertThat(states).containsSubsequence("ROLLING_BACK", "FAILED").last().isEqualTo("FAILED");
        List<String> reasons = JsonPath.read(detail, "$.transitions[*].reason");
        assertThat(reasons).last().isEqualTo("rolled back");
        assertThat((String) JsonPath.read(detail, "$.run.error.message")).contains("the target is down");
        assertThat(DownSinkFactory.CALLS).contains("prepare " + id, "rollback " + id);
        assertThat(DownSinkFactory.CALLS)
                .as("the server asked once")
                .filteredOn(c -> c.equals("rollback " + id))
                .hasSize(1);
    }

    @Test
    void aRunIsRolledBackByHandAndEndsAsItEndedBefore() throws Exception {
        String id = submit(job("again", "rows: 50", "down, on-failure: rollback"));
        await(id, "FAILED");
        mvc.perform(post("/api/v1/runs/" + id + "/rollback"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ROLLING_BACK"));
        long deadline = System.nanoTime() + 30_000_000_000L;
        String detail;
        do {
            Thread.sleep(20);
            detail = detail(id);
            assertThat(System.nanoTime()).as("rolled back again: %s", detail).isLessThan(deadline);
        } while (!"FAILED".equals(JsonPath.read(detail, "$.run.status")));
        List<String> reasons = JsonPath.read(detail, "$.transitions[*].reason");
        assertThat(reasons).contains("rolled back by hand").last().isEqualTo("rolled back");
        assertThat(DownSinkFactory.CALLS)
                .filteredOn(c -> c.equals("rollback " + id))
                .hasSize(2);
        assertThat((String) JsonPath.read(detail, "$.run.error.message")).contains("the target is down");
        List<Integer> attempts = JsonPath.read(detail, "$.attempts[*].attempt");
        assertThat(attempts).as("not retried").hasSize(1);
        String views = getJson("/api/v1/runs/" + id + "/attempts");
        List<String> results = JsonPath.read(views, "$[0].rollbacks[*].result");
        assertThat(results).containsExactly("SUCCEEDED", "SUCCEEDED");
        List<Boolean> byHand = JsonPath.read(views, "$[0].rollbacks[*].byHand");
        assertThat(byHand).containsExactly(false, true);
        assertThat(((Number) JsonPath.read(views, "$[0].rollbackDurationMs")).longValue())
                .isNotNegative();

        String kept = submit(job("kept", "rows: 50", "down"));
        await(kept, "FAILED");
        mvc.perform(post("/api/v1/runs/" + kept + "/rollback"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("on-failure: rollback")));
        String done = submit(job("done", "rows: 10"));
        await(done, "SUCCESS");
        mvc.perform(post("/api/v1/runs/" + done + "/rollback"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PF-CONF-0007"));
        mvc.perform(post("/api/v1/runs/nobody/rollback")).andExpect(status().isNotFound());
    }

    @Test
    void aSweepCleansUpWhatEndedRunsLeftOnceKeepStagingPassed() throws Exception {
        String due = submit(job("swept", "rows: 50", "down, on-failure: rollback, rollback.keep-staging: 0s"));
        await(due, "FAILED");
        String kept = submit(job("swept-later", "rows: 50", "down, on-failure: rollback"));
        await(kept, "FAILED");
        // as if the masters that rolled them back went away before the sinks forgot the runs
        DownSinkFactory.LEFT.addAll(List.of(due, kept, "not-a-run-of-this-server"));

        String sweep = mvc.perform(post("/api/v1/leftovers/sweep"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(DownSinkFactory.LEFT).doesNotContain(due).contains(kept, "not-a-run-of-this-server");
        assertThat((List<String>) JsonPath.read(sweep, "$.leftovers[?(@.runId == '" + due + "')].state"))
                .containsExactly("CLEANED");
        assertThat((List<String>) JsonPath.read(sweep, "$.leftovers[?(@.runId == '" + kept + "')].state"))
                .as("within keep-staging")
                .contains("KEPT");
        assertThat((List<String>) JsonPath.read(sweep, "$.leftovers[?(@.runId == 'not-a-run-of-this-server')].state"))
                .contains("UNKNOWN_RUN");
        assertThat((Integer) JsonPath.read(sweep, "$.orphanStagingObjects")).isPositive();
        List<String> reasons = JsonPath.read(detail(due), "$.transitions[*].reason");
        assertThat(reasons).last().asString().startsWith("rolled back what the run left on sink out");
        mvc.perform(get("/api/v1/leftovers"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.at").exists());
        DownSinkFactory.LEFT.clear();
    }

    @Test
    void listsRunsNewestFirstByPageStateAndJob() throws Exception {
        String first = submit(job("listed", "rows: 10"));
        await(first, "SUCCESS");
        String second = submit(job("listed", "rows: 10"));
        await(second, "SUCCESS");
        String page = mvc.perform(get("/api/v1/runs").param("job", "listed").param("limit", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.runs[0].id").value(second))
                .andReturn()
                .getResponse()
                .getContentAsString();
        String next = JsonPath.read(page, "$.next");
        mvc.perform(get("/api/v1/runs")
                        .param("job", "listed")
                        .param("limit", "1")
                        .param("page", next))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.runs[0].id").value(first))
                .andExpect(jsonPath("$.next").doesNotExist());
        mvc.perform(get("/api/v1/runs").param("job", "listed").param("status", "RUNNING", "QUEUE"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.runs").isEmpty());
        mvc.perform(get("/api/v1/runs").param("page", "not-a-page"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PF-CONF-0007"));
        mvc.perform(get("/api/v1/runs/nothing"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PF-CONF-0010"));
    }

    @Test
    void aRunTheMasterForgotFailsAsLost() throws Exception {
        String id = submit(job("forgotten", "unbounded: true, rows-per-second: 100"));
        await(id, "RUNNING");
        master.restart();
        String detail = await(id, "FAILED");
        assertThat((String) JsonPath.read(detail, "$.run.error.code")).isEqualTo("PF-CLUS-0016");
    }

    String getJson(String path) throws Exception {
        return mvc.perform(get(path))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
    }

    @Test
    void keepsTheMetricsAndAnalysisOfARunAfterTheMasterForgetsIt() throws Exception {
        String id = submit(job("measured", "rows: 400, rows-per-second: 800"));
        await(id, "SUCCESS");
        String metrics = getJson("/api/v1/runs/" + id + "/metrics");
        assertThat((Integer) JsonPath.read(metrics, "$.rowsRead")).isEqualTo(400);
        assertThat((Integer) JsonPath.read(metrics, "$.rowsWritten")).isEqualTo(400);
        assertThat((List<String>) JsonPath.read(metrics, "$.nodes[*].node")).containsExactly("src", "out");
        assertThat((List<String>) JsonPath.read(metrics, "$.subtasks[*].vertex"))
                .as("one chain, one task per subtask")
                .isNotEmpty()
                .containsOnly("src");
        assertThat((List<Integer>) JsonPath.read(metrics, "$.subtasks[*].rowsIn"))
                .as("the tasks read the rows of the run")
                .satisfies(rows -> assertThat(
                                rows.stream().mapToInt(Integer::intValue).sum())
                        .isEqualTo(400));
        assertThat((List<Object>) JsonPath.read(metrics, "$.edges"))
                .as("no exchange")
                .isEmpty();
        List<Integer> read = JsonPath.read(getJson("/api/v1/runs/" + id + "/metrics/history"), "$[*].rowsRead");
        assertThat(read)
                .as("samples while it ran and the last one")
                .isNotEmpty()
                .isSorted()
                .endsWith(400);
        assertThat((String) JsonPath.read(getJson("/api/v1/runs/" + id + "/analysis"), "$.schemaVersion"))
                .isNotBlank();
        assertThat((List<String>) JsonPath.read(getJson("/api/v1/runs/" + id + "/splits"), "$[*].state"))
                .isNotEmpty()
                .containsOnly("FINISHED");
        assertThat((List<String>) JsonPath.read(getJson("/api/v1/runs/" + id + "/tasks"), "$[*].state"))
                .isNotEmpty()
                .containsOnly("FINISHED");

        master.restart();
        assertThat((Integer) JsonPath.read(getJson("/api/v1/runs/" + id + "/metrics"), "$.rowsRead"))
                .as("kept by the server")
                .isEqualTo(400);
        assertThat((List<String>) JsonPath.read(getJson("/api/v1/runs/" + id + "/metrics"), "$.subtasks[*].vertex"))
                .as("with the tasks")
                .containsOnly("src");
        assertThat((String) JsonPath.read(getJson("/api/v1/runs/" + id + "/analysis"), "$.schemaVersion"))
                .isNotBlank();
        assertThat(getJson("/api/v1/runs/" + id + "/splits")).isEqualTo("[]");

        String tables = getJson("/api/v1/runs/" + id + "/tables");
        assertThat((List<String>) JsonPath.read(tables, "$.tables[*].node"))
                .as("kept by the server too")
                .containsExactly("src", "out");
        assertThat((List<String>) JsonPath.read(tables, "$.tables[*].state")).containsOnly("FINISHED");
        assertThat((List<Integer>) JsonPath.read(tables, "$.tables[*].rows")).containsOnly(400);
        assertThat((Boolean) JsonPath.read(tables, "$.truncated")).isFalse();
        mvc.perform(get("/api/v1/runs/nobody/tables")).andExpect(status().isNotFound());
    }

    @Test
    void readsTaskLogsThroughTheMaster() throws Exception {
        String id = submit(job("logged", "rows: 20"));
        await(id, "SUCCESS");
        String tasks = getJson("/api/v1/runs/" + id + "/tasks");
        String vertex = JsonPath.read(tasks, "$[0].vertex");
        var attempt = new org.devlive.pipeforge.engine.rpc.ExecutionAttemptId(id, vertex, 0, 0);
        java.nio.file.Path file = master.logs.path("logged", attempt);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "2026-11-17 08:00:00.000 INFO  reading\n2026-11-17 08:00:01.000 WARN  slow target\n");

        String chunk = mvc.perform(get("/api/v1/runs/" + id + "/logs")
                        .param("vertex", vertex)
                        .param("subtask", "0")
                        .param("contains", "slow"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat((String) JsonPath.read(chunk, "$.text"))
                .contains("slow target")
                .doesNotContain("reading");
        assertThat((Integer) JsonPath.read(chunk, "$.offset")).isPositive();
        mvc.perform(get("/api/v1/runs/" + id + "/logs")
                        .param("vertex", "nothing")
                        .param("subtask", "0"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PF-CLUS-0012"));
    }

    @Test
    void showsTheMasterAndItsWorkersWithTheirSlots() throws Exception {
        String id = master.manager
                .register(new org.devlive.pipeforge.engine.master.ResourceManager.WorkerSpec(
                        "0.1.0",
                        "w1:6124",
                        "w1:6125",
                        new org.devlive.pipeforge.engine.master.ResourceManager.Resources(8, 4L << 30, 0, 0),
                        4,
                        java.util.Map.of("zone", "a"),
                        "default",
                        new byte[32],
                        null))
                .workerId();
        master.manager.reserve(
                new org.devlive.pipeforge.engine.master.ResourceManager.FreeSlot(id, "w1:6124", "w1:6125", 0),
                "orders",
                "alloc-1");
        String cluster = getJson("/api/v1/cluster");
        assertThat((String) JsonPath.read(cluster, "$.master.address")).isEqualTo("in-process");
        assertThat((String) JsonPath.read(cluster, "$.master.protocol")).isEqualTo("1.0");
        assertThat((String) JsonPath.read(cluster, "$.masters[0].role")).isEqualTo("LEADER");
        assertThat((Object) JsonPath.read(cluster, "$.leadership"))
                .as("one master elects no leader")
                .isNull();
        assertThat((String) JsonPath.read(cluster, "$.workers[0].labels.zone")).isEqualTo("a");
        assertThat((Integer) JsonPath.read(cluster, "$.workers[0].cpuCores")).isEqualTo(8);
        assertThat((String) JsonPath.read(cluster, "$.workers[0].slots[0].job")).isEqualTo("orders");
        assertThat((Integer) JsonPath.read(cluster, "$.slots")).isEqualTo(4);
        assertThat((Integer) JsonPath.read(cluster, "$.slotsUsed")).isEqualTo(1);
        assertThat((Double) JsonPath.read(cluster, "$.usage")).isEqualTo(0.25);
        assertThat((Boolean) JsonPath.read(cluster, "$.workers[0].draining")).isFalse();
        assertThat((Object) JsonPath.read(cluster, "$.workers[0].health")).isNull();

        // the health of the last heartbeat
        master.manager.heartbeat(
                id,
                java.util.List.of(),
                java.util.List.of(),
                new org.devlive.pipeforge.engine.api.WorkerHealth(
                        750,
                        1000,
                        java.util.Map.of("pause", 2L, "fail", 1L),
                        new org.devlive.pipeforge.engine.api.WorkerHealth.HeapGuard(true, 85, 92, "run-1"),
                        3,
                        java.util.List.of(new org.devlive.pipeforge.engine.api.WorkerHealth.Leak(
                                "jdbc@0.1.0", "run-0", java.util.List.of("thread cleaner (its context class loader)"))),
                        400,
                        java.util.Map.of("run-1", 100L)));
        String healthy = getJson("/api/v1/cluster");
        assertThat((Integer) JsonPath.read(healthy, "$.workers[0].health.heapPercent"))
                .isEqualTo(75);
        assertThat((String) JsonPath.read(healthy, "$.workers[0].health.heapGuard.pausedRun"))
                .isEqualTo("run-1");
        assertThat((Integer) JsonPath.read(healthy, "$.workers[0].health.heapGuard.pauses"))
                .isEqualTo(2);
        assertThat((Integer) JsonPath.read(healthy, "$.workers[0].health.heapGuard.failures"))
                .isEqualTo(1);
        assertThat((Integer) JsonPath.read(healthy, "$.workers[0].health.leakedClassLoaders"))
                .isEqualTo(3);
        assertThat((String) JsonPath.read(healthy, "$.workers[0].health.recentLeaks[0].plugin"))
                .isEqualTo("jdbc@0.1.0");
        assertThat((Integer) JsonPath.read(healthy, "$.workers[0].health.diskQuotaBytes"))
                .isEqualTo(400);
        assertThat((String) JsonPath.read(healthy, "$.workers[0].health.runs[0].run"))
                .isEqualTo("run-1");
        assertThat((Integer) JsonPath.read(healthy, "$.workers[0].health.runs[0].quotaPercent"))
                .isEqualTo(25);

        // a drained worker shows it and is offered to no run, until it is uncordoned
        mvc.perform(post("/api/v1/cluster/workers/" + id + "/drain")).andExpect(status().isNoContent());
        assertThat((Boolean) JsonPath.read(getJson("/api/v1/cluster"), "$.workers[0].draining"))
                .isTrue();
        assertThat(master.manager.freeSlots(java.util.Map.of())).isEmpty();
        mvc.perform(post("/api/v1/cluster/workers/" + id + "/uncordon")).andExpect(status().isNoContent());
        assertThat((Boolean) JsonPath.read(getJson("/api/v1/cluster"), "$.workers[0].draining"))
                .isFalse();
        assertThat(master.manager.freeSlots(java.util.Map.of())).hasSize(3);
        mvc.perform(post("/api/v1/cluster/workers/nobody/drain"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PF-CLUS-0020"));
        // a master that elects no leader cannot hand over
        mvc.perform(post("/api/v1/cluster/failover"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PF-CLUS-0019"));
    }

    String preview(String yaml, String extra, int status) throws Exception {
        String body = "{\"definition\": \""
                + yaml.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"" + extra + "}";
        return mvc.perform(post("/api/v1/jobs/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().is(status))
                .andReturn()
                .getResponse()
                .getContentAsString();
    }

    static final String DOWN =
            """
            version: 1
            name: preview
            source:
              - id: src
                type: fake
                table: shop.orders
                columns:
                  - id INT64 NOT NULL
                  - amount DECIMAL(10, 2)
                %s
            sink:
              - { id: out, type: down }
            """;

    @Test
    void aDryRunShowsWhatTheSinkWouldReceiveAndWritesNothing() throws Exception {
        String result = preview(DOWN.formatted("rows: 30"), "", 200);
        assertThat((String) JsonPath.read(result, "$.outcome"))
                .as("the down sink never ran")
                .isEqualTo("COMPLETE");
        assertThat((String) JsonPath.read(result, "$.node")).isEqualTo("src");
        assertThat((String) JsonPath.read(result, "$.tables[0].table")).isEqualTo("shop.orders");
        assertThat((List<String>) JsonPath.read(result, "$.tables[0].columns[*].name"))
                .containsExactly("id", "amount");
        assertThat((List<Object>) JsonPath.read(result, "$.tables[0].rows")).hasSize(30);
        assertThat((Object) JsonPath.read(result, "$.tables[0].rows[0][1]"))
                .as("decimals as text")
                .isInstanceOf(String.class);
        assertThat((Integer) JsonPath.read(result, "$.rowsRead")).isEqualTo(30);
        assertThat((Object) JsonPath.read(result, "$.error")).isNull();
    }

    @Test
    void aPreviewStopsAtTheLimitOrTheTimeout() throws Exception {
        String limited = preview(DOWN.formatted("unbounded: true"), ", \"limit\": 10", 200);
        assertThat((String) JsonPath.read(limited, "$.outcome")).isEqualTo("LIMIT");
        assertThat((List<Object>) JsonPath.read(limited, "$.tables[0].rows")).hasSize(10);

        String slow = preview(
                DOWN.formatted("unbounded: true\n    rows-per-second: 2"),
                ", \"limit\": 100, \"timeoutSeconds\": 1",
                200);
        assertThat((String) JsonPath.read(slow, "$.outcome")).isEqualTo("TIMEOUT");
        assertThat((List<Object>) JsonPath.read(slow, "$.tables[0].rows")).hasSizeLessThan(100);
    }

    @Test
    void previewsANodeAndRefusesUnknownNodesAndInvalidJobs() throws Exception {
        String node = preview(DOWN.formatted("rows: 5"), ", \"node\": \"src\", \"limit\": 3", 200);
        assertThat((String) JsonPath.read(node, "$.node")).isEqualTo("src");
        assertThat((List<Object>) JsonPath.read(node, "$.tables[0].rows")).hasSize(3);
        assertThat((String) JsonPath.read(preview(DOWN.formatted("rows: 5"), ", \"node\": \"out\"", 200), "$.node"))
                .as("a sink shows its input")
                .isEqualTo("src");
        assertThat((String) JsonPath.read(preview(DOWN.formatted("rows: 5"), ", \"node\": \"nothing\"", 400), "$.code"))
                .isEqualTo("PF-CONF-0007");
        assertThat((String) JsonPath.read(preview(DOWN.formatted("rows: -1"), "", 422), "$.code"))
                .isEqualTo("PF-CONF-0002");
    }
}
