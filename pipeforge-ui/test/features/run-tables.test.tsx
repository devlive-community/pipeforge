/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import type { TableMetrics } from "@pipeforge/client";
import { screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { stateCounts, tableKey, visibleTables } from "@/features/run-detail/TablesTab";
import { usePreferences } from "@/state/preferences";
import { fakeServer, renderApp } from "../render";

const ID = "8f6c1b2e-0000-4000-8000-000000000022";

const RUN = {
  id: ID,
  job: "shop-sync",
  status: "RUNNING",
  submittedAt: "2026-11-30T08:00:00Z",
  startedAt: "2026-11-30T08:00:01Z",
  updatedAt: "2026-11-30T08:10:00Z",
};

const TABLES: TableMetrics[] = [
  { node: "src", table: "shop.orders", state: "RUNNING", rows: 120_000, rowsPerSecond: 2_400, failedBatches: 0 },
  { node: "src", table: "shop.people", state: "FINISHED", rows: 5_000, rowsPerSecond: 0, failedBatches: 0 },
  {
    node: "src",
    table: "shop.secret",
    state: "SKIPPED",
    rows: 0,
    rowsPerSecond: 0,
    failedBatches: 0,
    errorMessage: "permission denied for table secret",
  },
  {
    node: "out",
    table: "shop.orders",
    state: "RUNNING",
    rows: 119_000,
    rowsPerSecond: 2_500,
    failedBatches: 2,
    errorCode: "PF-SINK-0001",
    errorMessage: "duplicate key",
  },
  { node: "out", table: "shop.people", state: "WAITING", rows: 0, rowsPerSecond: 0, failedBatches: 0 },
];

const SCHEMAS = [
  {
    node: "src",
    side: "SOURCE",
    table: "shop.orders",
    version: 3,
    fingerprint: "4f1a9c0d2e7b8a6f",
    registeredAt: "2026-11-29T08:00:00Z",
    registeredBy: "run-1",
    columns: [
      { name: "id", type: "INT64", nullable: false },
      { name: "amount", type: "DECIMAL(10, 2)", nullable: true, comment: "in yuan" },
    ],
    primaryKey: ["id"],
    partitionKeys: [],
  },
  {
    node: "out",
    side: "SINK",
    table: "shop.orders",
    version: 1,
    fingerprint: "9b2c7d1e0a3f4b5c",
    registeredAt: "2026-11-30T08:00:01Z",
    registeredBy: ID,
    columns: [{ name: "id", type: "INT64", nullable: false }],
    primaryKey: ["id"],
    partitionKeys: [],
  },
];

function server(tables: TableMetrics[], truncated = false) {
  return fakeServer({
    [`/api/v1/runs/${ID}`]: { run: RUN, definition: "version: 1\n", transitions: [] },
    [`/api/v1/runs/${ID}/metrics`]: { elapsedMs: 0, nodes: [] },
    [`/api/v1/runs/${ID}/tables`]: { tables, truncated },
    [`/api/v1/runs/${ID}/schemas`]: SCHEMAS,
  });
}

describe("the tables of a run", () => {
  beforeEach(() => usePreferences.setState({ language: "en-US", theme: "system" }));

  it("counts, filters, searches and sorts tables", () => {
    expect(stateCounts(TABLES)).toEqual({ ALL: 5, WAITING: 1, RUNNING: 2, FINISHED: 1, FAILED: 0, SKIPPED: 1 });
    expect(visibleTables(TABLES, "RUNNING", "", "plan").map(tableKey)).toEqual(["src/shop.orders", "out/shop.orders"]);
    expect(visibleTables(TABLES, "ALL", "PEOPLE", "plan").map(tableKey)).toEqual([
      "src/shop.people",
      "out/shop.people",
    ]);
    expect(visibleTables(TABLES, "ALL", "out ", "rows").map(tableKey)).toEqual(["out/shop.orders", "out/shop.people"]);
    expect(visibleTables(TABLES, "ALL", "", "rate").map(tableKey)[0]).toBe("out/shop.orders");
  });

  it("lists every table with its state, rows, rate and error, and shows a chosen one's schemas", async () => {
    server(TABLES);
    const { router } = renderApp(`/runs/${ID}`);
    await userEvent.click(await screen.findByRole("tab", { name: "Tables" }));
    expect(router.state.location.search).toBe("?tab=tables");
    const list = await screen.findByRole("table", { name: "Tables of the run's sources and sinks" });
    expect(within(list).getAllByRole("row")).toHaveLength(6);
    expect(within(list).getByText("120,000")).toBeInTheDocument();
    expect(within(list).getByText("2,400 rows/s")).toBeInTheDocument();
    expect(within(list).getByText("Skipped")).toBeInTheDocument();
    expect(within(list).getByText("permission denied for table secret", { exact: false })).toBeInTheDocument();
    expect(within(list).getByText("PF-SINK-0001")).toBeInTheDocument();
    expect(screen.getByText("Choose a table to see its schema at each source and sink.")).toBeInTheDocument();

    // filter by state, then search
    await userEvent.click(screen.getByRole("radio", { name: "Skipped 1" }));
    expect(within(list).getAllByRole("row")).toHaveLength(2);
    await userEvent.click(screen.getByRole("radio", { name: "All 5" }));
    await userEvent.type(screen.getByRole("textbox", { name: "Search tables" }), "people");
    expect(within(list).getAllByRole("row")).toHaveLength(3);
    await userEvent.clear(screen.getByRole("textbox", { name: "Search tables" }));
    await userEvent.click(screen.getByRole("radio", { name: "Most rows" }));
    const first = within(list).getAllByRole("row")[1] as HTMLElement;
    expect(within(first).getByText("src")).toBeInTheDocument();

    // choose a table: its figures and the schemas the run registered, kept in the address
    await userEvent.click(within(list).getAllByRole("button", { name: "shop.orders" })[0] as HTMLElement);
    expect(router.state.location.search).toContain("table=src%2Fshop.orders");
    const source = await screen.findByRole("table", { name: "Columns of shop.orders at src" });
    expect(within(source).getByText("DECIMAL(10, 2)")).toBeInTheDocument();
    expect(within(source).getByText("in yuan")).toBeInTheDocument();
    expect(screen.getByRole("table", { name: "Columns of shop.orders at out" })).toBeInTheDocument();
    expect(screen.getByText("version 3")).toBeInTheDocument();
  });

  it("says when the run has more tables than it lists, and when it has none", async () => {
    server(TABLES.slice(0, 1), true);
    renderApp(`/runs/${ID}?tab=tables`);
    expect(
      await screen.findByText("Only the 1 tables with the most rows are listed; the run has more."),
    ).toBeInTheDocument();
  });

  it("shows an empty state for a run without tables", async () => {
    server([]);
    renderApp(`/runs/${ID}?tab=tables`);
    expect(await screen.findByText("No table yet")).toBeInTheDocument();
  });
});
