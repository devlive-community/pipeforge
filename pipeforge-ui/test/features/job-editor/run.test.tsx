/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { EXAMPLE_JOB } from "@/features/job-editor/example";
import { DRAFT_STORAGE_KEY } from "@/features/job-editor/useDraft";
import { usePreferences } from "@/state/preferences";
import { fakeServer, renderApp, SERVER } from "../../render";
import { JOB_SCHEMA } from "./schema-fixture";

const ID = "8f6c1b2e-0000-4000-8000-000000000009";

function server(overrides: Record<string, unknown> = {}) {
  return fakeServer({
    ...SERVER,
    "/api/v1/jobs/schema": JOB_SCHEMA,
    "/api/v1/jobs/validate": { valid: true, errors: [], warnings: [] },
    "/api/v1/explain": { plan: { nodes: [], warnings: [] }, text: "" },
    "/api/v1/cluster": { master: { address: "m:6123" }, masters: [], workers: [], slots: 0, slotsUsed: 0, usage: 0 },
    "/api/v1/runs": { id: ID, job: "orders-daily", status: "QUEUE" },
    [`/api/v1/runs/${ID}`]: {
      run: { id: ID, job: "orders-daily", status: "QUEUE", submittedAt: "2026-11-27T08:00:00Z" },
      definition: EXAMPLE_JOB,
      transitions: [],
    },
    [`/api/v1/runs/${ID}/metrics`]: { elapsedMs: 0, nodes: [] },
    ...overrides,
  });
}

async function openEditor() {
  renderApp("/editor");
  expect(await screen.findByText("Valid", {}, { timeout: 3000 })).toBeInTheDocument();
}

describe("running a job from the editor", () => {
  beforeEach(() => {
    usePreferences.setState({ language: "en-US", theme: "system" });
    localStorage.setItem(DRAFT_STORAGE_KEY, EXAMPLE_JOB);
  });

  it("submits the definition and opens the run", async () => {
    const requests = server();
    const { router } = renderApp("/editor");
    expect(await screen.findByText("Valid", {}, { timeout: 3000 })).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Run" }));
    await waitFor(() => expect(router.state.location.pathname).toBe(`/runs/${ID}`));
    const sent = requests.find((r) => r.path === "/api/v1/runs" && r.body !== "");
    expect(JSON.parse(sent?.body ?? "{}")).toEqual({ definition: EXAMPLE_JOB });
    // the draft stays for the next run
    expect(localStorage.getItem(DRAFT_STORAGE_KEY)).toBe(EXAMPLE_JOB);
  });

  it("keeps the job and says why when the server refuses the run", async () => {
    server({ "/api/v1/runs": [409, { code: "PF-RES-0001", message: "No slot is free" }] });
    await openEditor();
    await userEvent.click(screen.getByRole("button", { name: "Run" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("The run was not submitted: No slot is free");
    await userEvent.click(screen.getByRole("button", { name: "Dismiss" }));
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(screen.getByRole("heading", { level: 1 })).toHaveTextContent("orders-daily");
  });

  it("offers the dry run on a server without a master", async () => {
    const requests = server({
      "/api/v1/cluster": [503, { code: "PF-CLUS-0015", message: "The server has no master to run jobs on" }],
      "/api/v1/jobs/preview": { node: "", outcome: "FINISHED", elapsedMs: 5, rowsRead: 0, tables: [] },
    });
    await openEditor();
    expect(
      await screen.findByText(/The server has no master, so jobs cannot run on a cluster here/),
    ).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Dry run" }));
    await waitFor(() => expect(requests.some((r) => r.path === "/api/v1/jobs/preview")).toBe(true));
    expect(requests.some((r) => r.path === "/api/v1/runs")).toBe(false);
  });

  it("speaks Chinese", async () => {
    usePreferences.setState({ language: "zh-CN" });
    server();
    renderApp("/editor");
    expect(await screen.findByText("合法", {}, { timeout: 3000 })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "运行" })).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "更多运行方式" }));
    expect(screen.getByRole("menuitem", { name: "试运行" })).toBeInTheDocument();
  });
});
