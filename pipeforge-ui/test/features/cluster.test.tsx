/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import type { WorkerHealth } from "@pipeforge/client";
import { screen, within } from "@testing-library/react";
import { slotJobs } from "@/features/cluster/ClusterPage";
import { diskLevel, healthWarnings, heapLevel } from "@/features/cluster/WorkerHealth";
import { usePreferences } from "@/state/preferences";
import { fakeServer, renderApp } from "../render";

const WORKER = {
  id: "worker-1",
  rpcAddress: "10.0.0.11:6124",
  dataAddress: "10.0.0.11:6125",
  resourceGroup: "default",
  labels: { zone: "a", disk: "ssd" },
  cpuCores: 8,
  taskHeapBytes: 4 * 1024 ** 3,
  managedBytes: 1024 ** 3,
  networkBytes: 128 * 1024 ** 2,
  tasksRunning: 3,
  sinceHeartbeatMs: 1200,
  version: "0.1.0",
  slots: [
    { index: 0, allocated: true, job: "orders-daily" },
    { index: 1, allocated: true, job: "orders-daily" },
    { index: 2, allocated: true, job: "users-sync" },
    { index: 3, allocated: false },
  ],
};

const RUN = "3d0f9c1a-5b7e-4c2a-9f10-6a8e2b4c7d01";
const GiB = 1024 ** 3;

const HEALTH: WorkerHealth = {
  heapUsedBytes: 7 * GiB,
  heapMaxBytes: 8 * GiB,
  heapPercent: 88,
  heapGuard: { enabled: true, pausePercent: 85, failPercent: 92, pausedRun: RUN, pauses: 3, failures: 1 },
  leakedClassLoaders: 2,
  recentLeaks: [
    { plugin: "jdbc@0.1.0", run: "run-old", holders: ["thread cleanup (its context class loader)"] },
    { plugin: "kafka@0.1.0", run: "run-older", holders: [] },
  ],
  diskQuotaBytes: 10 * GiB,
  runs: [
    { run: RUN, usedBytes: 9.6 * GiB, quotaPercent: 96 },
    { run: "run-small", usedBytes: GiB, quotaPercent: 10 },
  ],
};

const CLUSTER = {
  master: { address: "10.0.0.10:6123", version: "0.1.0", protocol: "1.0", startedAt: "2026-11-17T07:00:00Z" },
  slots: 8,
  slotsUsed: 3,
  usage: 0.375,
  workers: [
    { ...WORKER, id: "worker-2", labels: {}, sinceHeartbeatMs: 21_000, slots: [{ index: 0, allocated: false }] },
    { ...WORKER, health: HEALTH },
  ],
};

describe("ClusterPage", () => {
  beforeEach(() => usePreferences.setState({ language: "en-US", theme: "system" }));

  it("shows the master, the slots and each worker", async () => {
    fakeServer({ "/api/v1/cluster": CLUSTER });
    renderApp("/cluster");
    expect(await screen.findByText("10.0.0.10:6123")).toBeInTheDocument();
    expect(screen.getByRole("heading", { level: 1, name: "Cluster" })).toBeInTheDocument();
    expect(screen.getByText("38%")).toBeInTheDocument();
    expect(screen.getByText("3 of 8 in use")).toBeInTheDocument();
    expect(screen.getByText("2 connected")).toBeInTheDocument();

    const first = screen.getByRole("heading", { level: 2, name: "worker-1" }).closest("section") as HTMLElement;
    expect(within(first).getByRole("img", { name: "Slots of worker-1: 3 of 4 in use" })).toBeInTheDocument();
    expect(within(first).getByText("orders-daily · 2 slot(s)")).toBeInTheDocument();
    expect(within(first).getByText("zone=a")).toBeInTheDocument();
    expect(within(first).getByText("4 GiB")).toBeInTheDocument();
    expect(within(first).getByText("1 s ago")).toBeInTheDocument();
    expect(within(first).queryByText("Late")).not.toBeInTheDocument();
  });

  it("shows the heap, the heap guard, leaks and the disk of each run", async () => {
    fakeServer({ "/api/v1/cluster": CLUSTER });
    const { router } = renderApp("/cluster");
    const first = (await screen.findByRole("heading", { level: 2, name: "worker-1" })).closest(
      "section",
    ) as HTMLElement;
    // what needs a look, most serious first
    const badges = ["Disk", "Heap 88%", "Run held back", "Leaks"];
    for (const badge of badges) expect(within(first).getByText(badge)).toBeInTheDocument();

    const health = within(first).getByRole("region", { name: "Health of worker-1" });
    const heap = within(health).getByRole("meter", { name: "Heap of worker-1" });
    expect(heap).toHaveAttribute("aria-valuenow", "88");
    expect(within(health).getByText("88% · 7 GiB of 8 GiB")).toHaveClass("text-warning");
    expect(
      within(health).getByText(
        "Heap guard: pauses the run holding the most at 85%, fails it at 92%; 3 pause(s), 1 failure(s) since the worker started.",
      ),
    ).toBeInTheDocument();
    expect(within(health).getByText("Holding back run")).toBeInTheDocument();

    const leaks = within(health).getByRole("list", { name: "Leaked class loaders of worker-1" });
    expect(within(leaks).getAllByRole("listitem")).toHaveLength(2);
    expect(within(leaks).getByText("thread cleanup (its context class loader)")).toBeInTheDocument();
    expect(
      within(leaks).getByText("No thread holds it: a static cache or a JVM-wide registration of the plugin does."),
    ).toBeInTheDocument();

    expect(within(health).getByText("Quota 10 GiB per run")).toBeInTheDocument();
    const disk = within(health).getByRole("list", { name: "Disk use of the runs on worker-1" });
    expect(within(disk).getByText("9.6 GiB · 96% of the quota")).toHaveClass("text-danger");
    expect(within(disk).getByRole("meter", { name: `Disk use of run ${RUN}` })).toHaveAttribute("aria-valuenow", "96");

    // a run links to its page
    const links = within(health).getAllByRole("link", { name: "3d0f9c1a…" });
    expect(links).toHaveLength(2);
    links[0]?.click();
    await screen.findByRole("heading", { level: 1 });
    expect(router.state.location.pathname).toBe(`/runs/${RUN}`);
  });

  it("says when a worker has not reported its health", async () => {
    fakeServer({ "/api/v1/cluster": CLUSTER });
    renderApp("/cluster");
    const second = (await screen.findByRole("heading", { level: 2, name: "worker-2" })).closest(
      "section",
    ) as HTMLElement;
    expect(
      within(second).getByText("Not reported yet: the worker sends its health with its next heartbeat."),
    ).toBeInTheDocument();
  });

  it("weighs the heap, the disk and what needs a look", () => {
    const at = (heapPercent: number, enabled = true) =>
      heapLevel({ ...HEALTH, heapPercent, heapGuard: { ...HEALTH.heapGuard, enabled } });
    expect(at(50)).toBe("ok");
    expect(at(85)).toBe("warning");
    expect(at(92)).toBe("danger");
    // without a guard: a warning from 85%, never a danger
    expect(at(99, false)).toBe("warning");
    expect(diskLevel(null)).toBe("ok");
    expect(diskLevel(79)).toBe("ok");
    expect(diskLevel(80)).toBe("warning");
    expect(diskLevel(95)).toBe("danger");
    expect(healthWarnings(null)).toEqual([]);
    expect(
      healthWarnings({
        ...HEALTH,
        heapPercent: 10,
        heapGuard: { ...HEALTH.heapGuard, pausedRun: undefined },
        leakedClassLoaders: 0,
        runs: [{ run: "r", usedBytes: 1, quotaPercent: 85 }],
      }),
    ).toEqual([{ id: "disk", level: "warning" }]);
    // without a quota nothing about the disk
    expect(
      healthWarnings({ ...HEALTH, heapPercent: 10, leakedClassLoaders: 0, runs: [{ run: "r", usedBytes: 1 }] }),
    ).toEqual([{ id: "paused", level: "warning" }]);
  });

  it("marks a worker whose heartbeat is late", async () => {
    fakeServer({ "/api/v1/cluster": CLUSTER });
    renderApp("/cluster");
    const second = (await screen.findByRole("heading", { level: 2, name: "worker-2" })).closest(
      "section",
    ) as HTMLElement;
    expect(within(second).getByText("Late")).toBeInTheDocument();
    expect(within(second).getByText("21 s ago")).toHaveClass("text-warning");
    expect(within(second).getByText("No labels")).toBeInTheDocument();
  });

  it("explains a server without a master", async () => {
    fakeServer({
      "/api/v1/cluster": [503, { code: "PF-CLUS-0015", message: "The server has no master to run jobs on" }],
    });
    renderApp("/cluster");
    expect(await screen.findByText("The server has no master")).toBeInTheDocument();
    expect(screen.getByText(/pipeforge\.master\.address/)).toBeInTheDocument();
  });

  it("explains an unreachable master", async () => {
    fakeServer({
      "/api/v1/cluster": [503, { code: "PF-CLUS-0008", message: "10.0.0.10:6123 cannot be reached: refused" }],
    });
    renderApp("/cluster");
    expect(await screen.findByText("The master cannot be reached")).toBeInTheDocument();
    expect(screen.getByText("10.0.0.10:6123 cannot be reached: refused")).toBeInTheDocument();
  });

  it("shows the health in Chinese", async () => {
    usePreferences.setState({ language: "zh-CN" });
    fakeServer({ "/api/v1/cluster": CLUSTER });
    renderApp("/cluster");
    expect(await screen.findByRole("region", { name: "worker-1 的健康状况" })).toBeInTheDocument();
    expect(screen.getByText("堆 88%")).toBeInTheDocument();
    expect(screen.getByText("9.6 GiB · 配额的 96%")).toBeInTheDocument();
  });

  it("explains a cluster without workers, in Chinese", async () => {
    usePreferences.setState({ language: "zh-CN" });
    fakeServer({ "/api/v1/cluster": { ...CLUSTER, workers: [], slots: 0, slotsUsed: 0, usage: 0 } });
    renderApp("/cluster");
    expect(await screen.findByText("没有已连接的 Worker")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "集群", current: "page" })).toBeInTheDocument();
  });

  it("counts the slots each job holds", () => {
    expect(slotJobs(WORKER)).toEqual([
      { job: "orders-daily", count: 2 },
      { job: "users-sync", count: 1 },
    ]);
  });
});
