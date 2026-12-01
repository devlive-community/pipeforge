/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { useState } from "react";
import { parse } from "yaml";
import {
  lossyColumns,
  readHints,
  ruleTone,
  SchemaPanel,
  warningCount,
  writeColumnHints,
  writeHintRules,
  type MappedTable,
} from "@/features/job-editor/SchemaPanel";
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

  it("reads and writes the type hints of a sink, one per line", () => {
    const job = "version: 1\nsink:\n  - id: created\n    type: jdbc-postgres\n    table: dw.users\n";
    const hinted = writeHintRules(
      writeColumnHints(job, "created", { "dw.users.note": "VARCHAR(500)", "dw.users.empty": "" }),
      "created",
      [
        { logical: "STRING(<=255)", native: "VARCHAR(255)" },
        { logical: "", native: "ignored" },
      ],
    );
    expect(hinted).toContain("    type-hints.columns:\n      dw.users.note: VARCHAR(500)\n");
    expect(hinted).toContain("    type-hints.rules:\n      - { logical: STRING(<=255), native: VARCHAR(255) }\n");
    expect(readHints(hinted, "created")).toEqual({
      columns: { "dw.users.note": "VARCHAR(500)" },
      rules: [{ logical: "STRING(<=255)", native: "VARCHAR(255)" }],
      nested: false,
    });
    expect(writeHintRules(writeColumnHints(hinted, "created", {}), "created", [])).toBe(job);
    expect(readHints("version: 1\nsink:\n  - { id: s, type: x, type-hints: { columns: {} } }\n", "s").nested).toBe(
      true,
    );
  });

  it("sets a column's native type and the hint rules of a sink, written into the job", async () => {
    const written: string[] = [];
    function Host() {
      const [source, setSource] = useState(
        "version: 1\nsink:\n  - id: created\n    type: jdbc-postgres\n    table: dw.users\n",
      );
      return (
        <SchemaPanel
          tables={[CREATED]}
          source={source}
          onChange={(next) => {
            written.push(next);
            setSource(next);
          }}
        />
      );
    }
    render(<Host />);
    const sink = () => parse(written.at(-1) ?? "").sink[0];
    await userEvent.click(screen.getByRole("button", { name: "Set the native type of user_id" }));
    await userEvent.type(screen.getByRole("textbox", { name: "Native type of user_id" }), "integer{Enter}");
    expect(sink()["type-hints.columns"]).toEqual({ "dw.users.user_id": "integer" });

    const rules = screen.getByRole("region", { name: "Type hint rules of created" });
    await userEvent.click(within(rules).getByRole("button", { name: "Add a rule" }));
    expect(sink()["type-hints.rules"]).toEqual([{ logical: "STRING(<=255)", native: "VARCHAR(255)" }]);
    const native = within(rules).getByRole("textbox", { name: "Native type" });
    await userEvent.clear(native);
    await userEvent.type(native, "text{Enter}");
    expect(sink()["type-hints.rules"]).toEqual([{ logical: "STRING(<=255)", native: "text" }]);
    await userEvent.click(within(rules).getByRole("button", { name: "Remove hint rule 1" }));
    expect(sink()["type-hints.rules"]).toBeUndefined();
  });
});
