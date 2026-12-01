/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import type { components } from "@pipeforge/client";
import { useState } from "react";
import { CommitInput } from "@/features/field-mapping/CommitInput";
import { readNodeOptions, setNodeList, setNodeMap } from "@/features/field-mapping/yamlEdit";
import { useT } from "@/i18n";
import { Badge, Button, Empty, IconButton, Table, type BadgeTone } from "@/ui";
import { CodeEditor } from "@/ui/CodeEditor";

export type MappedTable = components["schemas"]["MappedTable"];
type MappedColumn = components["schemas"]["MappedColumn"];

/** The tone of a rule: hints and lossy writes stand out, the defaults do not. */
export function ruleTone(rule: string | undefined): BadgeTone {
  if (!rule) return "neutral";
  if (rule.startsWith("type-hints.")) return "info";
  if (rule.startsWith("type.lossy")) return "warning";
  return "neutral";
}

/** The warnings of a table that name a column, as the type checks write them: column 'name' ... */
export function lossyColumns(table: MappedTable): Set<string> {
  const names = new Set<string>();
  for (const warning of table.warnings ?? []) {
    for (const match of warning.matchAll(/column '([^']+)'/g)) {
      if (match[1]) names.add(match[1]);
    }
  }
  return names;
}

/** The number of warnings across the tables, for the badge of the tab. */
export function warningCount(tables: MappedTable[]): number {
  return tables.reduce((sum, table) => sum + (table.warnings?.length ?? 0), 0);
}

/** A rule of {@code type-hints.rules}: a logical type pattern and the native type it becomes. */
export interface HintRule {
  logical: string;
  native: string;
}

/** The type hints a sink writes in flat keys; {@code nested} when it writes a type-hints map instead. */
export interface SinkHints {
  columns: Record<string, string>;
  rules: HintRule[];
  nested: boolean;
}

/** Reads the type hints of sink {@code node} from the job. */
export function readHints(source: string, node: string): SinkHints {
  const values = readNodeOptions(source, node, ["type-hints.columns", "type-hints.rules", "type-hints"]);
  const columns: Record<string, string> = {};
  const written = values["type-hints.columns"];
  if (written && typeof written === "object" && !Array.isArray(written)) {
    for (const [key, value] of Object.entries(written)) columns[key] = String(value);
  }
  const rules = Array.isArray(values["type-hints.rules"])
    ? (values["type-hints.rules"] as Record<string, unknown>[]).map((rule) => ({
        logical: String(rule.logical ?? ""),
        native: String(rule.native ?? ""),
      }))
    : [];
  return { columns, rules, nested: values["type-hints"] !== undefined };
}

/** The job with the column hints of {@code node}: one per line; none removes the key. */
export function writeColumnHints(source: string, node: string, columns: Record<string, string>): string {
  return setNodeMap(
    source,
    node,
    "type-hints.columns",
    Object.entries(columns).filter(([, value]) => value.trim() !== ""),
  );
}

/** The job with the hint rules of {@code node}: one per line; none removes the key. */
export function writeHintRules(source: string, node: string, rules: HintRule[]): string {
  return setNodeList(
    source,
    node,
    "type-hints.rules",
    rules.filter((rule) => rule.logical.trim() !== "").map((rule) => ({ logical: rule.logical, native: rule.native })),
  );
}

/** Editing the hints of the job, when the panel may write it. */
interface HintEditing {
  source: string;
  onChange: (source: string) => void;
}

function Mono({ children }: { children: string | undefined }) {
  return children ? (
    <span className="whitespace-nowrap font-mono text-xs">{children}</span>
  ) : (
    <span className="text-fg-muted">—</span>
  );
}

function MappingTable({ table, editing }: { table: MappedTable; editing?: HintEditing }) {
  const t = useT();
  const hints = editing && table.sink ? readHints(editing.source, table.sink) : undefined;
  const lossy = lossyColumns(table);
  const described = table.target !== undefined && table.target !== null;
  return (
    <Table<MappedColumn>
      caption={t("editor.schema.caption", { sink: table.sink ?? "", table: table.input ?? "" })}
      rowKey={(c) => c.column ?? ""}
      rows={table.columns ?? []}
      columns={[
        { key: "column", header: t("editor.column"), cell: (c) => <Mono>{c.column}</Mono> },
        { key: "source", header: t("editor.schema.source"), cell: (c) => <Mono>{c.source}</Mono> },
        {
          key: "sourceType",
          header: t("editor.schema.sourceType"),
          cell: (c) => <Mono>{c.sourceNativeType ?? c.sourceType}</Mono>,
        },
        { key: "type", header: t("editor.schema.logical"), cell: (c) => <Mono>{c.type}</Mono> },
        {
          key: "conversions",
          header: t("editor.schema.conversions"),
          cell: (c) =>
            c.conversions && c.conversions.length > 0 ? (
              <span className="flex flex-col gap-0.5">
                {c.conversions.map((step) => (
                  <span key={step} className="font-mono text-xs text-fg-muted">
                    {step}
                  </span>
                ))}
              </span>
            ) : (
              <span className="text-fg-muted">—</span>
            ),
        },
        ...(described
          ? [
              { key: "target", header: t("editor.schema.target"), cell: (c: MappedColumn) => <Mono>{c.target}</Mono> },
              {
                key: "targetType",
                header: t("editor.schema.targetType"),
                cell: (c: MappedColumn) => (
                  <span className="inline-flex items-center gap-2">
                    {editing && hints && !hints.nested && table.sink && table.target && c.target ? (
                      <HintCell
                        type={c.targetType}
                        hint={hints.columns[`${table.target}.${c.target}`]}
                        column={c.target}
                        onCommit={(native) =>
                          editing.onChange(
                            writeColumnHints(editing.source, table.sink ?? "", {
                              ...hints.columns,
                              [`${table.target}.${c.target}`]: native,
                            }),
                          )
                        }
                      />
                    ) : (
                      <Mono>{c.targetType}</Mono>
                    )}
                    {c.column && lossy.has(c.column) ? <Badge tone="warning">{t("editor.schema.lossy")}</Badge> : null}
                  </span>
                ),
              },
              {
                key: "rule",
                header: t("editor.schema.rule"),
                cell: (c: MappedColumn) =>
                  c.rule ? <Badge tone={ruleTone(c.rule)}>{c.rule}</Badge> : <span className="text-fg-muted">—</span>,
              },
            ]
          : []),
      ]}
    />
  );
}

/** The target type of a column, which a hint can set: shown, or edited after the pencil. */
function HintCell({
  type,
  hint,
  column,
  onCommit,
}: {
  type: string | undefined;
  hint: string | undefined;
  column: string;
  onCommit: (native: string) => void;
}) {
  const t = useT();
  const [open, setOpen] = useState(false);
  if (open) {
    return (
      <CommitInput
        label={t("editor.schema.hintOf", { column })}
        hideLabel
        mono
        value={hint ?? ""}
        placeholder={type}
        className="w-40"
        onCommit={(native) => {
          onCommit(native);
          setOpen(false);
        }}
      />
    );
  }
  return (
    <span className="inline-flex items-center gap-1">
      <Mono>{type}</Mono>
      <IconButton icon="code" label={t("editor.schema.editHint", { column })} onClick={() => setOpen(true)} />
    </span>
  );
}

/** The hint rules of a sink: a logical type pattern and the native type it becomes, in order. */
function HintRules({ sink, editing }: { sink: string; editing: HintEditing }) {
  const t = useT();
  const hints = readHints(editing.source, sink);
  if (hints.nested) {
    return <p className="text-xs text-fg-muted">{t("editor.schema.hintsNested", { sink })}</p>;
  }
  const write = (rules: HintRule[]) => editing.onChange(writeHintRules(editing.source, sink, rules));
  return (
    <section
      aria-label={t("editor.schema.hintRules", { sink })}
      className="space-y-2 rounded-card border border-border bg-surface px-3 py-2"
    >
      <div className="flex items-center justify-between gap-2">
        <div>
          <span className="text-sm font-medium text-fg">{t("editor.schema.hintRules", { sink })}</span>
          <p className="text-xs text-fg-muted">{t("editor.schema.hintRulesHint")}</p>
        </div>
        <Button
          size="sm"
          icon="plus"
          onClick={() => write([...hints.rules, { logical: "STRING(<=255)", native: "VARCHAR(255)" }])}
        >
          {t("editor.schema.addHintRule")}
        </Button>
      </div>
      {hints.rules.map((rule, index) => (
        <div key={index} className="grid items-end gap-2 sm:grid-cols-[1fr_1fr_auto]">
          <CommitInput
            label={t("editor.schema.logicalPattern")}
            mono
            value={rule.logical}
            onCommit={(logical) => write(hints.rules.map((r, i) => (i === index ? { ...r, logical } : r)))}
          />
          <CommitInput
            label={t("editor.schema.nativeType")}
            mono
            value={rule.native}
            onCommit={(native) => write(hints.rules.map((r, i) => (i === index ? { ...r, native } : r)))}
          />
          <IconButton
            icon="trash"
            label={t("editor.schema.removeHintRule", { index: index + 1 })}
            onClick={() => write(hints.rules.filter((_, i) => i !== index))}
          />
        </div>
      ))}
    </section>
  );
}

function TableSection({ table, editing }: { table: MappedTable; editing?: HintEditing }) {
  const t = useT();
  const statements = table.statements ?? [];
  const described = table.target !== undefined && table.target !== null;
  return (
    <section
      aria-label={t("editor.schema.caption", { sink: table.sink ?? "", table: table.input ?? "" })}
      className="rounded-card border border-border bg-surface"
    >
      <header className="flex flex-wrap items-center gap-x-3 gap-y-1 border-b border-border px-3 py-2">
        <span className="font-mono text-sm text-fg">
          [{table.sink}] ← {table.input}
          {described ? ` → ${table.target}` : ""}
        </span>
        {described ? (
          <>
            <Badge tone={table.exists ? "neutral" : "primary"}>
              {t(table.exists ? "editor.schema.exists" : "editor.schema.created")}
            </Badge>
            <span className="text-xs text-fg-muted">{table.saveMode}</span>
          </>
        ) : (
          <span className="text-xs text-fg-muted">{t("editor.schema.undescribed")}</span>
        )}
      </header>
      <MappingTable table={table} editing={editing} />
      {(table.warnings ?? []).length > 0 ? (
        <ul className="border-t border-border px-3 py-2 text-xs text-warning">
          {(table.warnings ?? []).map((warning) => (
            <li key={warning}>{warning}</li>
          ))}
        </ul>
      ) : null}
      {described ? (
        <div className="border-t border-border px-3 py-2">
          <div className="mb-1 text-xs font-medium text-fg-muted">{t("editor.schema.statements")}</div>
          {statements.length > 0 ? (
            <CodeEditor
              className="h-40 rounded-control border border-border"
              label={t("editor.schema.statementsOf", { table: table.target ?? "" })}
              language="sql"
              readOnly
              value={statements.map((s) => `${s};`).join("\n\n")}
            />
          ) : (
            <p className="text-sm text-fg-muted">{t("editor.schema.nothingToRun")}</p>
          )}
        </div>
      ) : null}
    </section>
  );
}

/**
 * Every table a sink receives, column by column from its source to the target (unified schema
 * design, section 11), with the statements the sink runs before its first write: what {@code
 * pipeforge schema mapping} and {@code schema ddl} show.
 */
export function SchemaPanel({
  tables,
  source,
  onChange,
}: {
  tables: MappedTable[];
  source?: string;
  onChange?: (source: string) => void;
}) {
  const t = useT();
  if (tables.length === 0) {
    return <Empty icon="sink" title={t("editor.schema.empty")} description={t("editor.schema.emptyHint")} />;
  }
  const editing = source !== undefined && onChange ? { source, onChange } : undefined;
  // the hint rules once per sink that prepares tables, before its first table
  const firsts = new Set<MappedTable>();
  const seen = new Set<string>();
  for (const table of tables) {
    if (table.target && table.sink && !seen.has(table.sink)) {
      seen.add(table.sink);
      firsts.add(table);
    }
  }
  return (
    <div className="flex h-full min-h-0 flex-col gap-3 overflow-auto p-4">
      {tables.map((table) => (
        <div key={`${table.sink ?? ""}/${table.input ?? ""}`} className="space-y-3">
          {editing && firsts.has(table) ? <HintRules sink={table.sink ?? ""} editing={editing} /> : null}
          <TableSection table={table} editing={editing} />
        </div>
      ))}
    </div>
  );
}
