/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import { screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { lossyColumns, ruleTone, warningCount, type MappedTable } from "@/features/job-editor/SchemaPanel";
import { DRAFT_STORAGE_KEY } from "@/features/job-editor/useDraft";
import { usePreferences } from "@/state/preferences";
import { fakeServer, renderApp, SERVER } from "../../render";
import { JOB_SCHEMA } from "./schema-fixture";

const CREATED: MappedTable = {
  sink: "created",
  input: "crm.users",
  target: "dw.users",
  exists: false,
  saveMode: "CREATE_IF_NOT_EXISTS / APPEND",
  columns: [
    {
      column: "user_id",
      type: "INT64 NOT NULL",
      conversions: ["[tidy] produces user_id"],
      target: "user_id",
      targetType: "bigint",
      rule: "mapping table",
    },
    {
      column: "note",
      source: "src.crm.users.note",
      sourceType: "STRING",
      type: "STRING",
      conversions: [],
      target: "note",
      targetType: "VARCHAR(500)",
      rule: "type-hints.columns: dw.users.note",
    },
  ],
  statements: ['CREATE TABLE "dw"."users" (\n  "user_id" bigint NOT NULL,\n  "note" VARCHAR(500)\n)'],
  warnings: ["column 'note' (STRING) written as STRING(500): values longer than 500 are truncated"],
};

const KEPT: MappedTable = {
  sink: "kept",
  input: "crm.users",
  target: "dw.kept",
  exists: true,
  saveMode: "CREATE_IF_NOT_EXISTS / APPEND",
  columns: [
    {
      column: "user_id",
      type: "INT64 NOT NULL",
      conversions: [],
      target: "USER_ID",
      targetType: "int8",
      rule: "existing table",
    },
  ],
  statements: [],
  warnings: [],
};

const PRINTED: MappedTable = {
  sink: "print",
  input: "crm.users",
  columns: [{ column: "user_id", type: "INT64 NOT NULL", conversions: [] }],
  statements: [],
  warnings: [],
};

function server(mappings: MappedTable[]) {
  fakeServer({
    ...SERVER,
    "/api/v1/jobs/schema": JOB_SCHEMA,
    "/api/v1/jobs/validate": { valid: true, errors: [], warnings: [] },
    "/api/v1/explain": { plan: { nodes: [], warnings: [] }, text: "", mappings },
  });
}

async function openSchema() {
  renderApp("/editor");
  expect(await screen.findByText("Valid", {}, { timeout: 3000 })).toBeInTheDocument();
  await userEvent.click(await screen.findByRole("tab", { name: /^Schema/ }));
}

describe("job editor schema", () => {
  beforeEach(() => {
    usePreferences.setState({ language: "en-US", theme: "system" });
    localStorage.removeItem(DRAFT_STORAGE_KEY);
  });

  it("shows every column from its source to its target with the rule and the statements", async () => {
    server([CREATED, KEPT, PRINTED]);
    await openSchema();
    expect(screen.getByRole("tab", { name: /^Schema/ })).toHaveTextContent("1");

    const created = screen.getByRole("region", { name: "Columns of crm.users into sink created" });
    expect(within(created).getByText("[created] ← crm.users → dw.users")).toBeInTheDocument();
    expect(within(created).getByText("Will be created")).toBeInTheDocument();
    const table = within(created).getByRole("table");
    expect(within(table).getByText("[tidy] produces user_id")).toBeInTheDocument();
    expect(within(table).getByText("type-hints.columns: dw.users.note")).toBeInTheDocument();
    expect(within(table).getByText("Lossy")).toBeInTheDocument();
    expect(within(created).getByText(/values longer than 500 are truncated/)).toBeInTheDocument();
    const statements = within(created).getByRole("textbox", { name: "Statements for dw.users" });
    expect(statements).toHaveAttribute("aria-readonly", "true");
    expect(statements.textContent).toContain('CREATE TABLE "dw"."users" (');

    const kept = screen.getByRole("region", { name: "Columns of crm.users into sink kept" });
    expect(within(kept).getByText("Exists")).toBeInTheDocument();
    expect(within(kept).getByText("existing table")).toBeInTheDocument();
    expect(within(kept).getByText("Nothing to run: the table is kept as it is.")).toBeInTheDocument();

    const printed = screen.getByRole("region", { name: "Columns of crm.users into sink print" });
    expect(within(printed).getByText("This sink does not say how it writes the columns.")).toBeInTheDocument();
    expect(within(printed).queryByRole("columnheader", { name: "Rule" })).toBeNull();
    expect(within(printed).queryByText("Statements before the first write")).toBeNull();
  });

  it("says when no sink receives a table", async () => {
    server([]);
    await openSchema();
    expect(screen.getByText("No sink receives a table")).toBeInTheDocument();
  });

  it("finds the lossy columns and the tones of the rules", () => {
    expect([...lossyColumns(CREATED)]).toEqual(["note"]);
    expect(warningCount([CREATED, KEPT])).toBe(1);
    expect(ruleTone("type-hints.rules[0]: DECIMAL")).toBe("info");
    expect(ruleTone("type.lossy: allow")).toBe("warning");
    expect(ruleTone("mapping table")).toBe("neutral");
    expect(ruleTone(undefined)).toBe("neutral");
  });
});
