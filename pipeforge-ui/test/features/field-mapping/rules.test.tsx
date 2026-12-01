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
import { MappingEditor } from "@/features/field-mapping/MappingEditor";
import { deriveRows, rulesOf, scopeOptions, withPlan, type SchemaColumn } from "@/features/field-mapping/model";
import { moved, ruleSummary } from "@/features/field-mapping/RulesPanel";
import { readMapper } from "@/features/field-mapping/yamlEdit";
import { usePreferences } from "@/state/preferences";

const JOB = `version: 1
name: shop
source:
  - { id: src, type: fake }
transform:
  - id: map
    type: field-mapper
    rules:
      - { match-column: "^is_(.*)$", to: "\${1}_flag" }
      - { match-column: ".*password.*", drop: true }
    add-columns:
      _source_table: "\${table}"
sink:
  - { id: out, type: console }
`;

const COLUMNS = [
  { name: "id", type: "INT64", nullable: false },
  { name: "is_active", type: "INT8", nullable: true },
  { name: "user_password", type: "STRING", nullable: true },
];

/** The plan of the job: what the server made of the rules, for two tables. */
const table = (id: string) => ({
  input: { id, columns: COLUMNS, primaryKey: ["id"] },
  output: {
    id,
    columns: [
      { name: "id", type: "INT64", nullable: false },
      {
        name: "active_flag",
        type: "INT8",
        nullable: true,
        mappedFrom: "is_active",
        mappedBy: "rules[1]: match-column ^is_(.*)$ -> to ${1}_flag",
      },
      { name: "_source_table", type: "STRING", nullable: false, mappedBy: "add-columns" },
    ],
    primaryKey: ["id"],
  },
});

const NODE = {
  id: "map",
  kind: "transform",
  type: "field-mapper",
  inputTables: [table("shop.orders").input, table("shop.user").input],
  outputTables: [table("shop.orders").output, table("shop.user").output],
};

function setup(job = JOB) {
  const written: string[] = [];
  function Host() {
    const [source, setSource] = useState(job);
    return (
      <MappingEditor
        source={source}
        nodeId="map"
        node={NODE as never}
        stale={false}
        onChange={(next) => {
          written.push(next);
          setSource(next);
        }}
      />
    );
  }
  render(<Host />);
  return written;
}

const mapper = (yaml: string) => parse(yaml).transform[0];

describe("the rules of the field mapping editor", () => {
  beforeEach(() => usePreferences.setState({ language: "en-US", theme: "system" }));

  it("shows the columns as the plan made them, and filters them by rule", () => {
    const options = readMapper(JOB, "map");
    expect(options).not.toBeNull();
    if (!options) return;
    const columns: SchemaColumn[] = COLUMNS;
    const rows = withPlan(deriveRows(options, columns), table("shop.orders").output.columns, options);
    expect(rows.map((r) => r.name)).toEqual(["id", "active_flag", "_source_table"]);
    expect(rows[1]?.rule).toContain("rules[1]");
    expect(rows[2]?.added).toBe(true);
    expect(rulesOf(rows)).toEqual(["rules[1]: match-column ^is_(.*)$ -> to ${1}_flag", "add-columns"]);
    expect(scopeOptions({ ...options, perTable: { "shop.user": { drop: ["id"] } } }, "shop.user").drop).toEqual(["id"]);
    expect(ruleSummary({ "match-column": "x", drop: "true" })).toBe("match-column x → drop");
    expect(moved([1, 2, 3], 2, -1)).toEqual([1, 3, 2]);
    expect(moved([1, 2, 3], 0, -1)).toEqual([1, 2, 3]);
  });

  it("previews the rules of each table and filters the columns by the rule that made them", async () => {
    setup();
    const outputs = screen.getByRole("region", { name: "Output columns" });
    expect(within(outputs).getByText("active_flag")).toBeInTheDocument();
    expect(within(outputs).queryByText("user_password")).toBeNull();
    expect(within(outputs).getByText("_source_table")).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Filter by rule" }));
    await userEvent.click(screen.getByRole("menuitemradio", { name: "add-columns" }));
    expect(within(outputs).queryByText("active_flag")).toBeNull();
    expect(within(outputs).getByText("_source_table")).toBeInTheDocument();
    await userEvent.click(within(outputs).getByText("_source_table"));
    expect(screen.getByText("_source_table comes from add-columns; edit it under Rules.")).toBeInTheDocument();
  });

  it("edits, moves and removes rules and added columns", async () => {
    const written = setup();
    await userEvent.click(screen.getByRole("radio", { name: "Rules (2)" }));
    const second = screen.getByRole("listitem", { name: "Rule 2" });
    await userEvent.click(within(second).getByRole("button", { name: "Move rule 2 up" }));
    expect(mapper(written.at(-1) ?? "").rules).toEqual([
      { "match-column": ".*password.*", drop: true },
      { "match-column": "^is_(.*)$", to: "${1}_flag" },
    ]);
    const first = screen.getByRole("listitem", { name: "Rule 1" });
    await userEvent.click(within(first).getByRole("radio", { name: "Rename or retype" }));
    const type = within(first).getByRole("textbox", { name: "type" });
    await userEvent.type(type, "STRING(64){Enter}");
    expect(mapper(written.at(-1) ?? "").rules[0]).toEqual({ "match-column": ".*password.*", type: "STRING(64)" });
    await userEvent.click(screen.getByRole("button", { name: "Add a rule" }));
    expect(mapper(written.at(-1) ?? "").rules).toHaveLength(3);
    await userEvent.click(screen.getByRole("button", { name: "Remove rule 3" }));
    expect(mapper(written.at(-1) ?? "").rules).toHaveLength(2);

    const added = screen.getByRole("region", { name: "Added columns" });
    const value = within(added).getByRole("textbox", { name: "Value" });
    await userEvent.clear(value);
    await userEvent.type(value, "${{db}.${{table}{Enter}");
    expect(mapper(written.at(-1) ?? "")["add-columns"]).toEqual({ _source_table: "${db}.${table}" });
    await userEvent.click(within(added).getByRole("button", { name: "Remove _source_table" }));
    expect(mapper(written.at(-1) ?? "")["add-columns"]).toBeUndefined();
  });

  it("writes the changes for one table into per-table, starting from the node's settings", async () => {
    const written = setup();
    await userEvent.click(screen.getByRole("radio", { name: "shop.user" }));
    await userEvent.click(screen.getByRole("radio", { name: "shop.user only" }));
    await userEvent.click(screen.getByRole("radio", { name: "Drop" }));
    expect(mapper(written.at(-1) ?? "")["per-table"]).toEqual({ "shop.user": { others: "drop" } });
    expect(mapper(written.at(-1) ?? "").others).toBeUndefined();

    await userEvent.click(screen.getByRole("radio", { name: /^Rules/ }));
    const tables = screen.getByRole("region", { name: "Tables with their own settings" });
    expect(within(tables).getByText("0 entries, 0 dropped, others: drop")).toBeInTheDocument();
    await userEvent.click(within(tables).getByRole("button", { name: "Use the node's settings" }));
    expect(mapper(written.at(-1) ?? "")["per-table"]).toBeUndefined();
  });
});
