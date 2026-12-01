/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import { act, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { evidenceValue, rates, waitShare } from "@/features/run-detail/analysis";
import { edgeWidthFor } from "@/features/run-detail/PlanTab";
import { formatBytes } from "@/features/runs/format";
import { usePreferences } from "@/state/preferences";
import { fakeServer, renderApp } from "../render";

const ID = "8f6c1b2e-0000-4000-8000-000000000001";

const RUN = {
  id: ID,
  job: "orders-daily",
  status: "RUNNING",
  submittedAt: "2026-11-17T08:00:00Z",
  startedAt: "2026-11-17T08:00:01Z",
  updatedAt: "2026-11-17T08:01:00Z",
};

const METRICS = {
  elapsedMs: 60_000,
  parallelism: 2,
  rowsRead: 120_000,
  rowsWritten: 118_000,
  rowsInFlight: 2_000,
  rowsDirty: 3,
  readRowsPerSecond: 2_000,
  writeRowsPerSecond: 1_966.7,
  readerWaitMs: 84_000,
  writerWaitMs: 0,
  throttleWaitMs: 0,
  backpressuredMs: 0,
  splitsTotal: 8,
  splitsFinished: 6,
  nodes: [
    { node: "in", rowsIn: 0, rowsOut: 120_000, counters: { charsetReplacements: 1_234 } },
    { node: "out", rowsIn: 118_000, rowsOut: 118_000 },
  ],
  subtasks: [
    {
      vertex: "in",
      subtask: 0,
      worker: "worker-a",
      rowsIn: 90_000,
      rowsOut: 90_000,
      runningMs: 60_000,
      idleMs: 6_000,
      backpressuredMs: 30_000,
    },
    {
      vertex: "in",
      subtask: 1,
      worker: "worker-b",
      rowsIn: 30_000,
      rowsOut: 30_000,
      runningMs: 60_000,
      idleMs: 0,
      backpressuredMs: 0,
    },
  ],
  edges: [
    { source: "in", target: "out", localBytes: 1_536, remoteBytes: 3_145_728, creditWaitMs: 1_200, queuedBuffers: 4 },
  ],
};

const ANALYSIS = {
  schemaVersion: "2",
  job: "orders-daily",
  status: "RUNNING",
  windowFromMs: 0,
  windowToMs: 60_000,
  rates: [
    { node: "in", rowsInPerSecond: 0, rowsOutPerSecond: 2000 },
    { node: "out", rowsInPerSecond: 1966.7, rowsOutPerSecond: 1966.7 },
  ],
  bottleneck: {
    kind: "TARGET",
    node: "out",
    evidence: [{ metric: "readerWaitShare", node: null, value: 0.7 }],
    advice: [
      { code: "sink-parallelism", text: "Raise the parallelism of out" },
      { code: "some-new-rule", text: "Something the UI does not know yet" },
    ],
  },
};

const SAMPLES = [
  { at: "2026-11-17T08:00:10Z", rowsRead: 0, rowsWritten: 0 },
  { at: "2026-11-17T08:00:20Z", rowsRead: 20_000, rowsWritten: 19_000 },
  { at: "2026-11-17T08:00:30Z", rowsRead: 40_000, rowsWritten: 39_000 },
];

const DEFINITION = `version: 1
name: orders-daily
source:
  - id: in
    type: fake
sink:
  - id: out
    type: jdbc
    inputs: [in]
`;

function server(overrides: Record<string, unknown> = {}) {
  return fakeServer({
    [`/api/v1/runs/${ID}`]: { run: RUN, definition: DEFINITION, transitions: [] },
    [`/api/v1/runs/${ID}/metrics`]: METRICS,
    [`/api/v1/runs/${ID}/analysis`]: ANALYSIS,
    [`/api/v1/runs/${ID}/metrics/history`]: SAMPLES,
    ...overrides,
  });
}

describe("RunDetailPage", () => {
  beforeEach(() => usePreferences.setState({ language: "en-US", theme: "system" }));

  it("shows the run, its progress, waits and bottleneck", async () => {
    server();
    renderApp(`/runs/${ID}`);
    expect(await screen.findByRole("heading", { level: 1, name: "orders-daily" })).toBeInTheDocument();
    expect(screen.getByText("Running")).toBeInTheDocument();
    expect(screen.getByText(ID)).toBeInTheDocument();
    expect(await screen.findByText("6 of 8 splits read")).toBeInTheDocument();
    expect(screen.getByText("75%")).toBeInTheDocument();
    // 84 s of waiting over 60 s of two tasks
    const readerWait = screen.getByText("Readers waited for the target").parentElement as HTMLElement;
    expect(within(readerWait).getByText("70%")).toBeInTheDocument();
    expect(await screen.findByText("The target is the slowest part")).toBeInTheDocument();
    expect(screen.getByText("at out")).toBeInTheDocument();
    expect(screen.getByText("Raise the parallelism of out.")).toBeInTheDocument();
    expect(screen.getByText("Something the UI does not know yet")).toBeInTheDocument();
  });

  it("shows a skewed task and the edge of a network limit as evidence", async () => {
    server({
      [`/api/v1/runs/${ID}/analysis`]: {
        ...ANALYSIS,
        bottleneck: {
          kind: "SKEW",
          node: "in",
          evidence: [
            { metric: "subtaskRowsIn", node: "in", value: 90_000, subtask: 1, target: null },
            { metric: "medianRowsIn", node: "in", value: 30_000, subtask: null, target: null },
            { metric: "skewFactor", node: "in", value: 3, subtask: null, target: null },
            { metric: "remoteBytes", node: "in", value: 5_000, subtask: null, target: "out" },
          ],
          advice: [{ code: "split-evenly", text: "Let in make more and smaller splits" }],
        },
      },
    });
    renderApp(`/runs/${ID}`);
    expect(await screen.findByText("One task does far more than the others of its chain")).toBeInTheDocument();
    expect(screen.getByText("subtask 1 of in · subtaskRowsIn")).toBeInTheDocument();
    expect(screen.getByText("× 3")).toBeInTheDocument();
    expect(screen.getByText("in → out · remoteBytes")).toBeInTheDocument();
    expect(
      screen.getByText("Let in make more and smaller splits, so that its readers get similar shares."),
    ).toBeInTheDocument();
  });

  it("draws the metrics over time in the metrics tab, kept in the address", async () => {
    server();
    const { router } = renderApp(`/runs/${ID}`);
    await userEvent.click(await screen.findByRole("tab", { name: "Metrics" }));
    expect(router.state.location.search).toBe("?tab=metrics");
    expect(
      await screen.findByRole("img", {
        name: /Read and write rates\. Now 2,000 rows\/s read and 2,000 rows\/s written/,
      }),
    ).toBeInTheDocument();
    expect(screen.getByRole("img", { name: /40,000 rows read and 39,000 rows written/ })).toBeInTheDocument();
    const nodes = screen.getByRole("table", { name: "Nodes" });
    expect(within(nodes).getAllByText("118,000")).toHaveLength(2);
    const subtasks = screen.getByRole("table", { name: "Subtasks" });
    expect(within(subtasks).getByText("worker-b")).toBeInTheDocument();
    expect(within(subtasks).getAllByText("90,000")).toHaveLength(2);
    // busy 40%, idle 10%, backpressured 50% for the skewed task
    expect(within(subtasks).getByText("40%")).toBeInTheDocument();
    expect(within(subtasks).getByText("50%")).toBeInTheDocument();
    const edges = screen.getByRole("table", { name: "Edges" });
    expect(within(edges).getByText("in → out")).toBeInTheDocument();
    expect(within(edges).getByText("1.5 KiB")).toBeInTheDocument();
    expect(within(edges).getByText("3 MiB")).toBeInTheDocument();
    expect(within(edges).getByText("1 s")).toBeInTheDocument();
  });

  it("explains an empty subtask list and leaves out edges a run does not have", async () => {
    server({ [`/api/v1/runs/${ID}/metrics`]: { ...METRICS, subtasks: [], edges: [] } });
    renderApp(`/runs/${ID}?tab=metrics`);
    expect(await screen.findByText("No task reported metrics yet.")).toBeInTheDocument();
    expect(screen.queryByRole("table", { name: "Edges" })).toBeNull();
  });

  it("draws the execution graph with rows, rates and the bottleneck", async () => {
    server();
    const { router } = renderApp(`/runs/${ID}?tab=plan`);
    const graph = await screen.findByRole("group", { name: "Execution graph of the run" });
    expect(within(graph).getByText("120K rows · 2K/s")).toBeInTheDocument();
    // a sink shows the rows it took
    expect(within(graph).getByText("118K rows · 2K/s")).toBeInTheDocument();
    const sink = within(graph).getByRole("button", { name: "out, sink jdbc, the bottleneck of the run" });
    expect(screen.getByText("Choose a node in the graph to see its rows, bytes and rates.")).toBeInTheDocument();
    expect(screen.getByText("The target is the slowest part")).toBeInTheDocument();

    await userEvent.click(sink);
    expect(router.state.location.search).toBe("?tab=plan&node=out");
    expect(sink).toHaveAttribute("aria-pressed", "true");
    expect(screen.getByRole("heading", { level: 2, name: "out" })).toBeInTheDocument();
    expect(screen.getByText("The run analysis finds this node to be the bottleneck; see below.")).toBeInTheDocument();
    expect(screen.getAllByText("1,967 rows/s")).toHaveLength(2);
    expect(screen.queryByRole("region", { name: "Plugin metrics" })).toBeNull();

    await userEvent.click(within(graph).getByRole("button", { name: /^in, source/ }));
    const plugin = screen.getByRole("region", { name: "Plugin metrics" });
    expect(within(plugin).getByText("charsetReplacements")).toBeInTheDocument();
    expect(within(plugin).getByText("1,234")).toBeInTheDocument();

    await userEvent.click(screen.getByRole("tab", { name: "Overview" }));
    expect(router.state.location.search).toBe("");
  });

  it("labels the edges between chains and shows the tasks of a chain with the skewed one marked", async () => {
    const requests = server({
      [`/api/v1/runs/${ID}/metrics`]: {
        ...METRICS,
        subtasks: [
          {
            vertex: "in",
            subtask: 0,
            worker: "worker-a",
            rowsIn: 9_000,
            rowsOut: 9_000,
            runningMs: 10_000,
            idleMs: 0,
            backpressuredMs: 4_000,
          },
          {
            vertex: "in",
            subtask: 1,
            worker: "worker-b",
            rowsIn: 1_000,
            rowsOut: 1_000,
            runningMs: 10_000,
            idleMs: 8_000,
            backpressuredMs: 0,
          },
          {
            vertex: "in",
            subtask: 2,
            worker: "worker-c",
            rowsIn: 1_000,
            rowsOut: 1_000,
            runningMs: 10_000,
            idleMs: 8_000,
            backpressuredMs: 0,
          },
          {
            vertex: "out",
            subtask: 0,
            worker: "worker-a",
            rowsIn: 11_000,
            rowsOut: 11_000,
            runningMs: 10_000,
            idleMs: 0,
            backpressuredMs: 0,
          },
        ],
        edges: [
          {
            source: "in",
            target: "out",
            localBytes: 1_024,
            remoteBytes: 3_145_728,
            creditWaitMs: 900,
            queuedBuffers: 2,
          },
        ],
      },
      [`/api/v1/runs/${ID}/analysis`]: {
        ...ANALYSIS,
        bottleneck: {
          kind: "SKEW",
          node: "in",
          evidence: [
            { metric: "subtaskRowsIn", node: "in", value: 9_000, subtask: 0, target: null },
            { metric: "medianRowsIn", node: "in", value: 1_000, subtask: null, target: null },
            { metric: "skewFactor", node: "in", value: 9, subtask: null, target: null },
          ],
          advice: [{ code: "split-evenly", text: "Let in make more and smaller splits" }],
        },
      },
      "/api/v1/explain": {
        plan: { edges: [{ from: "in", to: "out", partition: "hash(id)", specified: true }] },
        text: "",
      },
    });
    const { router } = renderApp(`/runs/${ID}?tab=plan`);
    const graph = await screen.findByRole("group", { name: "Execution graph of the run" });
    const edge = await within(graph).findByRole("note", { name: "Edge in → out: hash(id)" });
    expect(requests.find((r) => r.path === "/api/v1/explain")?.body).toContain("version: 1");
    act(() => edge.focus());
    expect(
      await screen.findByText(
        "hash(id), as the job says · 2,000 rows/s · 3 MiB over the network · senders backpressured 13%",
      ),
    ).toBeInTheDocument();

    expect(
      screen.getByText("Task #0 of chain in took × 9 the median rows of its chain; the others wait for it."),
    ).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Show in" }));
    expect(router.state.location.search).toBe("?tab=plan&node=in");
    const tasks = screen.getByRole("table", { name: "Tasks of chain in" });
    expect(within(tasks).getAllByRole("row")).toHaveLength(4);
    const first = within(tasks).getAllByRole("row")[1]!;
    expect(within(first).getByText("skewed")).toBeInTheDocument();
    expect(within(first).getByText("60%")).toBeInTheDocument();
    expect(within(tasks).getAllByText("skewed")).toHaveLength(1);
  });

  it("shows no edge labels inside one chain and none before the run reports its chains", async () => {
    server({ [`/api/v1/runs/${ID}/metrics`]: { ...METRICS, subtasks: [], edges: [] } });
    renderApp(`/runs/${ID}?tab=plan`);
    const graph = await screen.findByRole("group", { name: "Execution graph of the run" });
    expect(within(graph).queryByRole("note")).toBeNull();
  });

  it("explains a run without a definition", async () => {
    server({ [`/api/v1/runs/${ID}`]: { run: RUN, transitions: [] } });
    renderApp(`/runs/${ID}?tab=plan`);
    expect(
      await screen.findByText("The server has no definition of this run, so there is no graph to show."),
    ).toBeInTheDocument();
  });

  it("explains a chart without samples and a run without analysis", async () => {
    server({
      [`/api/v1/runs/${ID}/analysis`]: undefined,
      [`/api/v1/runs/${ID}/metrics/history`]: [],
    });
    renderApp(`/runs/${ID}?tab=metrics`);
    expect(await screen.findAllByText(/The chart appears once the server has two samples/)).toHaveLength(2);
    await userEvent.click(screen.getByRole("tab", { name: "Overview" }));
    expect(await screen.findByText("There is no analysis of this run.")).toBeInTheDocument();
  });

  it("says when the run does not exist", async () => {
    fakeServer({ [`/api/v1/runs/${ID}`]: [404, { code: "PF-CONF-0010", message: "There is no run" }] });
    renderApp(`/runs/${ID}`);
    expect(await screen.findByText(`There is no run ${ID}.`)).toBeInTheDocument();
  });

  it("is reached from the run list and stays under Runs in the navigation", async () => {
    server({ "/api/v1/runs": { runs: [RUN] } });
    const { router } = renderApp("/runs");
    await userEvent.click(await screen.findByRole("link", { name: "orders-daily" }));
    expect(router.state.location.pathname).toBe(`/runs/${ID}`);
    expect(screen.getByRole("link", { name: "Runs", current: "page" })).toBeInTheDocument();
  });

  it("speaks Chinese", async () => {
    usePreferences.setState({ language: "zh-CN" });
    server();
    renderApp(`/runs/${ID}`);
    expect(await screen.findByText("目标端最慢")).toBeInTheDocument();
    expect(screen.getByText("调高 out 的并行度。")).toBeInTheDocument();
  });
});

describe("run analysis helpers", () => {
  it("derives rates between samples", () => {
    const { read, write } = rates(SAMPLES);
    expect(read.map((p) => p.y)).toEqual([2000, 2000]);
    expect(write.map((p) => p.y)).toEqual([1900, 2000]);
  });

  it("shows shares as percentages", () => {
    expect(evidenceValue("readerWaitShare", 0.704)).toBe("70%");
    expect(evidenceValue("rowsRead", 1234.56)).toBe("1,234.6");
    expect(waitShare({ elapsedMs: 0, parallelism: 1 }, 10)).toBe(0);
    expect(waitShare({ elapsedMs: 1000, parallelism: 1 }, 5000)).toBe(1);
  });

  it("sizes edges by rate and formats bytes", () => {
    expect(edgeWidthFor(undefined, 100)).toBeUndefined();
    expect(edgeWidthFor(0, 100)).toBe(1.5);
    expect(edgeWidthFor(100, 100)).toBe(8);
    expect(edgeWidthFor(50, 0)).toBeUndefined();
    expect(formatBytes(512, "en-US")).toBe("512 B");
    expect(formatBytes(1536, "en-US")).toBe("1.5 KiB");
    expect(formatBytes(3.2 * 1024 ** 3, "en-US")).toBe("3.2 GiB");
  });
});
