/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import type { components } from "@pipeforge/client";
import { useT } from "@/i18n";
import { Badge, Empty, Table, type BadgeTone } from "@/ui";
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

function Mono({ children }: { children: string | undefined }) {
  return children ? (
    <span className="whitespace-nowrap font-mono text-xs">{children}</span>
  ) : (
    <span className="text-fg-muted">—</span>
  );
}

function MappingTable({ table }: { table: MappedTable }) {
  const t = useT();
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
                    <Mono>{c.targetType}</Mono>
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

function TableSection({ table }: { table: MappedTable }) {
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
      <MappingTable table={table} />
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
export function SchemaPanel({ tables }: { tables: MappedTable[] }) {
  const t = useT();
  if (tables.length === 0) {
    return <Empty icon="sink" title={t("editor.schema.empty")} description={t("editor.schema.emptyHint")} />;
  }
  return (
    <div className="flex h-full min-h-0 flex-col gap-3 overflow-auto p-4">
      {tables.map((table) => (
        <TableSection key={`${table.sink ?? ""}/${table.input ?? ""}`} table={table} />
      ))}
    </div>
  );
}
