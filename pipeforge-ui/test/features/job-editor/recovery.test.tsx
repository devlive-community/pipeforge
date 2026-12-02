/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { readEnvOptions, setEnvOption } from "@/features/field-mapping/yamlEdit";
import { EXAMPLE_JOB } from "@/features/job-editor/example";
import { applicableSettings, codesOf, readSinkFailure, writeSinkFailure } from "@/features/job-editor/RecoveryPanel";
import { DRAFT_STORAGE_KEY } from "@/features/job-editor/useDraft";
import { usePreferences } from "@/state/preferences";
import { fakeServer, renderApp, SERVER } from "../../render";
import { JOB_SCHEMA } from "./schema-fixture";

const JOB = `version: 1
name: demo
env:
  parallelism: 2
  # nested settings are kept nested
  checkpoint:
    interval: 30s
source:
  - { id: orders, type: fake }
sink:
  - { id: print, type: console }
`;

const BARE = `version: 1
name: demo
source:
  - { id: orders, type: fake }
sink:
  - { id: print, type: console }
`;

describe("the failure handling of sinks", () => {
  const NESTED = `version: 1
name: demo
source:
  - { id: orders, type: fake }
sink:
  - id: out
    type: jdbc
    on-failure: rollback
    rollback: { strategy: delete-by-run }
`;

  it("reads flat and nested rollback options by their flat keys", () => {
    expect(readSinkFailure(NESTED, "out")).toEqual({ "on-failure": "rollback", "rollback.strategy": "delete-by-run" });
    expect(readSinkFailure(BARE, "print")).toEqual({});
  });

  it("writes into the rollback map when the sink has one, else flat", () => {
    const nested = writeSinkFailure(NESTED, "out", "rollback.keep-staging", "2h");
    expect(nested).toContain("rollback: { strategy: delete-by-run, keep-staging: 2h }");
    expect(readSinkFailure(nested, "out")["rollback.keep-staging"]).toBe("2h");
    expect(writeSinkFailure(NESTED, "out", "rollback.strategy", undefined)).not.toContain("rollback:");
    const flat = writeSinkFailure(BARE, "print", "on-failure", "rollback");
    expect(readSinkFailure(flat, "print")).toEqual({ "on-failure": "rollback" });
  });
});

describe("writing env settings", () => {
  it("reads flat and nested keys by their full names", () => {
    expect(readEnvOptions(JOB)).toEqual({ parallelism: 2, "checkpoint.interval": "30s" });
    expect(readEnvOptions(EXAMPLE_JOB)).toMatchObject({
      parallelism: 2,
      variables: { biz_date: "${date:yyyy-MM-dd,-1d}" },
    });
    expect(readEnvOptions("not: [valid")).toEqual({});
  });

  it("changes a key where it is written and adds new ones flat", () => {
    let text = setEnvOption(JOB, "checkpoint.interval", "1m");
    expect(text).toContain("  checkpoint:\n    interval: 1m\n");
    text = setEnvOption(text, "restart.strategy", "exponential-backoff");
    expect(text).toContain("    interval: 1m\n  restart.strategy: exponential-backoff\nsource:");
    text = setEnvOption(text, "retry.on", ["TRANSIENT", "PF-CONN-0001"]);
    expect(text).toContain("  retry.on: [TRANSIENT, PF-CONN-0001]\n");
    expect(readEnvOptions(text)["retry.on"]).toEqual(["TRANSIENT", "PF-CONN-0001"]);
    // the comment stays
    expect(text).toContain("  # nested settings are kept nested\n");
  });

  it("removes a key, and a nested map it leaves empty", () => {
    const text = setEnvOption(JOB, "checkpoint.interval", undefined);
    expect(text).not.toContain("checkpoint");
    expect(text).toContain("env:\n  parallelism: 2\n");
    expect(setEnvOption(JOB, "timeout.run", undefined)).toBe(JOB);
  });

  it("creates env before the first node section", () => {
    expect(setEnvOption(BARE, "timeout.run", "2h")).toBe(
      "version: 1\nname: demo\nenv:\n  timeout.run: 2h\nsource:\n  - { id: orders, type: fake }\nsink:\n  - { id: print, type: console }\n",
    );
    expect(setEnvOption("version: 1\nname: demo\nenv:\nsource: []\n", "retry.attempts", 3)).toBe(
      "version: 1\nname: demo\nenv:\n  retry.attempts: 3\nsource: []\n",
    );
    expect(setEnvOption("version: 1\nenv: {}\n", "retry.attempts", 3)).toBe("version: 1\nenv: { retry.attempts: 3 }\n");
    expect(setEnvOption("not: [valid", "retry.attempts", 3)).toBe("not: [valid");
  });
});

describe("which recovery settings apply", () => {
  const keys = (group: Parameters<typeof applicableSettings>[0], env: Record<string, unknown>) =>
    applicableSettings(group, env).map((s) => s.key);

  it("follows checkpoints, the restart strategy, retries and the run timeout", () => {
    expect(keys("checkpoint", {})).toHaveLength(9);
    expect(keys("checkpoint", { "checkpoint.enabled": false })).toEqual(["checkpoint.enabled"]);
    expect(keys("restart", {})).toEqual(["restart.strategy", "restart.attempts", "restart.delay"]);
    expect(keys("restart", { "restart.strategy": "none" })).toEqual(["restart.strategy"]);
    expect(keys("restart", { "restart.strategy": "failure-rate" })).toEqual([
      "restart.strategy",
      "restart.delay",
      "restart.max-failures",
      "restart.interval",
    ]);
    expect(keys("restart", { "restart.strategy": "exponential-backoff" })).toContain("restart.reset-after");
    expect(keys("retry", {})).toEqual(["retry.attempts"]);
    expect(keys("retry", { "retry.attempts": 2 })).toHaveLength(7);
    expect(keys("timeout", {})).toEqual(["timeout.run", "timeout.queue"]);
    expect(keys("timeout", { "timeout.run": "1h" })).toContain("timeout.action");
  });

  it("reads codes separated by commas or spaces", () => {
    expect(codesOf("TRANSIENT, PF-CONN-0001  CONN")).toEqual(["TRANSIENT", "PF-CONN-0001", "CONN"]);
    expect(codesOf(" , ")).toBeUndefined();
    expect(codesOf(undefined)).toBeUndefined();
    expect(codesOf(["A"])).toEqual(["A"]);
  });
});

describe("the recovery settings of the job editor", () => {
  beforeEach(() => {
    usePreferences.setState({ language: "en-US", theme: "system" });
    localStorage.removeItem(DRAFT_STORAGE_KEY);
  });

  function server() {
    fakeServer({
      ...SERVER,
      "/api/v1/jobs/schema": JOB_SCHEMA,
      "/api/v1/jobs/validate": { valid: true, errors: [], warnings: [] },
      "/api/v1/explain": { plan: { nodes: [], warnings: [] }, text: "" },
    });
  }

  it("writes each change into env and shows the settings that apply", async () => {
    localStorage.setItem(DRAFT_STORAGE_KEY, EXAMPLE_JOB);
    server();
    renderApp("/editor");
    await screen.findByText("Valid", {}, { timeout: 3000 });
    await userEvent.click(screen.getByRole("radio", { name: "Recovery" }));

    const checkpoints = screen.getByRole("region", { name: "Checkpoints" });
    const interval = within(checkpoints).getByRole("textbox", { name: "Value of checkpoint.interval" });
    await userEvent.type(interval, "30s{Enter}");
    await waitFor(() => expect(localStorage.getItem(DRAFT_STORAGE_KEY)).toContain("  checkpoint.interval: 30s\n"));

    // the waits of the chosen restart strategy
    const restart = screen.getByRole("region", { name: "Restart strategy" });
    expect(within(restart).getByRole("textbox", { name: "Value of restart.attempts" })).toBeInTheDocument();
    await userEvent.click(within(restart).getByRole("button", { name: "Value of restart.strategy" }));
    await userEvent.click(screen.getByRole("menuitemradio", { name: "exponential-backoff" }));
    await waitFor(() =>
      expect(localStorage.getItem(DRAFT_STORAGE_KEY)).toContain("  restart.strategy: exponential-backoff\n"),
    );
    expect(within(restart).queryByRole("textbox", { name: "Value of restart.attempts" })).not.toBeInTheDocument();
    expect(within(restart).getByRole("textbox", { name: "Value of restart.multiplier" })).toBeInTheDocument();

    // retries: the rest shows once there are attempts, and codes become a list
    const retry = screen.getByRole("region", { name: "Run retry" });
    expect(within(retry).queryByRole("textbox", { name: "Value of retry.on" })).not.toBeInTheDocument();
    await userEvent.type(within(retry).getByRole("textbox", { name: "Value of retry.attempts" }), "2{Enter}");
    const on = await within(retry).findByRole("textbox", { name: "Value of retry.on" });
    await userEvent.type(on, "TRANSIENT, PF-CONN-0001{Enter}");
    await waitFor(() =>
      expect(localStorage.getItem(DRAFT_STORAGE_KEY)).toContain("  retry.on: [TRANSIENT, PF-CONN-0001]\n"),
    );
    expect(within(retry).getByRole("textbox", { name: "Value of retry.on" })).toHaveValue("TRANSIENT, PF-CONN-0001");

    // a number out of range is not written
    const multiplier = within(retry).getByRole("textbox", { name: "Value of retry.backoff.multiplier" });
    await userEvent.type(multiplier, "0.5{Enter}");
    expect(within(retry).getByText("Outside 1 – 1000")).toBeInTheDocument();
    expect(localStorage.getItem(DRAFT_STORAGE_KEY)).not.toContain("multiplier");

    // the timeout action only with a run timeout
    const timeout = screen.getByRole("region", { name: "Timeouts" });
    await userEvent.type(within(timeout).getByRole("textbox", { name: "Value of timeout.run" }), "2h{Enter}");
    await userEvent.click(await within(timeout).findByRole("button", { name: "Value of timeout.action" }));
    await userEvent.click(screen.getByRole("menuitemradio", { name: "savepoint" }));
    await waitFor(() => expect(localStorage.getItem(DRAFT_STORAGE_KEY)).toContain("  timeout.action: savepoint\n"));

    // turning checkpoints off hides their other settings; default removes the key again
    const enabled = within(checkpoints).getByRole("radiogroup", { name: "Value of checkpoint.enabled" });
    await userEvent.click(within(enabled).getByRole("radio", { name: "false" }));
    expect(
      within(checkpoints).queryByRole("textbox", { name: "Value of checkpoint.interval" }),
    ).not.toBeInTheDocument();
    await userEvent.click(within(enabled).getByRole("radio", { name: "default" }));
    await waitFor(() => expect(localStorage.getItem(DRAFT_STORAGE_KEY)).not.toContain("checkpoint.enabled"));

    // the definition is there to read
    await userEvent.click(screen.getByRole("radio", { name: "YAML" }));
    expect(screen.getByTestId("code-editor")).toHaveTextContent("restart.strategy: exponential-backoff");
  });

  it("sets what each sink does when a run fails, showing the strategy once it rolls back", async () => {
    localStorage.setItem(DRAFT_STORAGE_KEY, BARE);
    server();
    renderApp("/editor");
    await screen.findByText("Valid", {}, { timeout: 3000 });
    await userEvent.click(screen.getByRole("radio", { name: "Recovery" }));
    const sinks = screen.getByRole("region", { name: "Sinks" });
    expect(within(sinks).getByText("print")).toBeInTheDocument();
    expect(within(sinks).queryByRole("button", { name: "Value of rollback.strategy" })).not.toBeInTheDocument();
    await userEvent.click(within(sinks).getByRole("button", { name: "Value of on-failure" }));
    await userEvent.click(screen.getByRole("menuitemradio", { name: "rollback" }));
    await waitFor(() => expect(localStorage.getItem(DRAFT_STORAGE_KEY)).toContain("on-failure: rollback"));
    await userEvent.click(await within(sinks).findByRole("button", { name: "Value of rollback.strategy" }));
    await userEvent.click(screen.getByRole("menuitemradio", { name: "staging-swap" }));
    await waitFor(() => expect(localStorage.getItem(DRAFT_STORAGE_KEY)).toContain("rollback.strategy: staging-swap"));
  });

  it("goes back to the node options when a node is chosen", async () => {
    localStorage.setItem(DRAFT_STORAGE_KEY, EXAMPLE_JOB);
    server();
    renderApp("/editor");
    await screen.findByText("Valid", {}, { timeout: 3000 });
    await userEvent.click(screen.getByRole("radio", { name: "Recovery" }));
    expect(screen.getByRole("region", { name: "Timeouts" })).toBeInTheDocument();
    await userEvent.click(screen.getByRole("radio", { name: "Topology" }));
    await userEvent.click(screen.getByRole("button", { name: /^orders,/ }));
    expect(screen.getByRole("radio", { name: "Node" })).toHaveAttribute("aria-checked", "true");
    expect(screen.queryByRole("region", { name: "Timeouts" })).not.toBeInTheDocument();
  });

  it("speaks Chinese", async () => {
    usePreferences.setState({ language: "zh-CN" });
    localStorage.setItem(DRAFT_STORAGE_KEY, EXAMPLE_JOB);
    server();
    renderApp("/editor");
    await userEvent.click(await screen.findByRole("radio", { name: "恢复" }));
    expect(screen.getByRole("region", { name: "重启策略" })).toBeInTheDocument();
    expect(screen.getByText("失败的运行开始新尝试的次数；0 表示不重试。")).toBeInTheDocument();
  });
});
