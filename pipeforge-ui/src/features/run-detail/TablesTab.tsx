/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import { useState } from "react";
import type { TableMetrics, TableSchema } from "@pipeforge/client";
import { useRunSchemas, useRunTables } from "@/api/queries";
import { formatCount } from "@/features/runs/format";
import { useT, type MessageKey } from "@/i18n";
import { usePreferences } from "@/state/preferences";
import { Badge, Button, Card, DescriptionList, Empty, Input, SegmentedControl, Table, type BadgeTone } from "@/ui";
import { LoadingPanel } from "@/ui/LoadingPanel";

export const TABLE_STATES = ["WAITING", "RUNNING", "FINISHED", "FAILED", "SKIPPED"] as const;
export type TableState = (typeof TABLE_STATES)[number];
export type TableSort = "plan" | "rows" | "rate";

const STATE_TONES: Record<TableState, BadgeTone> = {
  WAITING: "neutral",
  RUNNING: "info",
  FINISHED: "success",
  FAILED: "danger",
  SKIPPED: "warning",
};

const STATE_LABELS: Record<TableState, MessageKey> = {
  WAITING: "runDetail.tables.states.WAITING",
  RUNNING: "runDetail.tables.states.RUNNING",
  FINISHED: "runDetail.tables.states.FINISHED",
  FAILED: "runDetail.tables.states.FAILED",
  SKIPPED: "runDetail.tables.states.SKIPPED",
};

/** How a table is named in the address: {@code node/table}. */
export function tableKey(table: Pick<TableMetrics, "node" | "table">): string {
  return `${table.node ?? ""}/${table.table ?? ""}`;
}

/** How many tables are in each state, and in all. */
export function stateCounts(tables: TableMetrics[]): Record<TableState | "ALL", number> {
  const counts = { ALL: tables.length, WAITING: 0, RUNNING: 0, FINISHED: 0, FAILED: 0, SKIPPED: 0 };
  for (const table of tables) {
    const state = (table.state ?? "WAITING") as TableState;
    if (state in counts) counts[state]++;
  }
  return counts;
}

/**
 * The tables to show: those in {@code state} ({@code ALL} for every one) whose node or name holds
 * {@code query}, in the order of the plan, or with the most rows or the fastest first.
 */
export function visibleTables(
  tables: TableMetrics[],
  state: TableState | "ALL",
  query: string,
  sort: TableSort,
): TableMetrics[] {
  const needle = query.trim().toLowerCase();
  const shown = tables.filter(
    (table) =>
      (state === "ALL" || table.state === state) &&
      (needle === "" || `${table.node ?? ""} ${table.table ?? ""}`.toLowerCase().includes(needle)),
  );
  if (sort === "rows") return [...shown].sort((a, b) => (b.rows ?? 0) - (a.rows ?? 0));
  if (sort === "rate") return [...shown].sort((a, b) => (b.rowsPerSecond ?? 0) - (a.rowsPerSecond ?? 0));
  return shown;
}

/**
 * The tables of a run's sources and sinks: the state, rows, rate and last error of each, to filter
 * by state, search and sort; a chosen table shows the schemas the run registered for it.
 */
export function TablesTab({
  id,
  live,
  selected,
  onSelect,
}: {
  id: string;
  live: boolean;
  selected: string | null;
  onSelect: (table: string) => void;
}) {
  const t = useT();
  const language = usePreferences((s) => s.language);
  const tables = useRunTables(id, live);
  const schemas = useRunSchemas(id);
  const [state, setState] = useState<TableState | "ALL">("ALL");
  const [query, setQuery] = useState("");
  const [sort, setSort] = useState<TableSort>("plan");

  if (tables.isPending) return <LoadingPanel className="min-h-32" />;
  if (tables.isError) {
    return (
      <Card>
        <p className="text-sm text-danger">{t("runDetail.tables.failed", { message: tables.error.message })}</p>
      </Card>
    );
  }
  const all = tables.data?.tables ?? [];
  if (all.length === 0) {
    return (
      <Card>
        <Empty icon="source" title={t("runDetail.tables.none")} description={t("runDetail.tables.noneHint")} />
      </Card>
    );
  }
  const counts = stateCounts(all);
  const shown = visibleTables(all, state, query, sort);
  const chosen = all.find((table) => tableKey(table) === selected);
  return (
    <div className="space-y-4">
      <Card>
        <div className="flex flex-wrap items-end gap-3">
          <SegmentedControl
            label={t("runDetail.tables.filter")}
            value={state}
            onChange={(next) => setState(next as TableState | "ALL")}
            segments={[
              { id: "ALL", label: t("runDetail.tables.all", { count: counts.ALL }) },
              ...TABLE_STATES.filter((s) => counts[s] > 0).map((s) => ({
                id: s,
                label: `${t(STATE_LABELS[s])} ${counts[s]}`,
              })),
            ]}
          />
          <Input
            label={t("runDetail.tables.search")}
            hideLabel
            icon="search"
            placeholder={t("runDetail.tables.search")}
            value={query}
            onChange={(e) => setQuery(e.target.value)}
            className="w-64"
          />
          <div className="ml-auto">
            <SegmentedControl
              label={t("runDetail.tables.sort")}
              value={sort}
              onChange={(next) => setSort(next as TableSort)}
              segments={[
                { id: "plan", label: t("runDetail.tables.sorts.plan") },
                { id: "rows", label: t("runDetail.tables.sorts.rows") },
                { id: "rate", label: t("runDetail.tables.sorts.rate") },
              ]}
            />
          </div>
        </div>
        {tables.data?.truncated ? (
          <p className="mt-3 text-sm text-warning">{t("runDetail.tables.truncated", { count: all.length })}</p>
        ) : null}
      </Card>
      <Card>
        <Table
          caption={t("runDetail.tables.caption")}
          rows={shown}
          rowKey={(table) => tableKey(table)}
          empty={t("runDetail.tables.noMatch")}
          columns={[
            {
              key: "table",
              header: t("runDetail.tables.table"),
              cell: (table) => (
                <Button
                  size="sm"
                  variant={chosen && tableKey(table) === tableKey(chosen) ? "secondary" : "ghost"}
                  aria-pressed={chosen !== undefined && tableKey(table) === tableKey(chosen)}
                  onClick={() => onSelect(tableKey(table))}
                  className="-ml-2.5 font-mono"
                >
                  {table.table}
                </Button>
              ),
            },
            {
              key: "node",
              header: t("runDetail.tables.node"),
              cell: (table) => <span className="font-mono">{table.node}</span>,
            },
            {
              key: "state",
              header: t("runDetail.tables.state"),
              cell: (table) => {
                const s = (table.state ?? "WAITING") as TableState;
                return <Badge tone={STATE_TONES[s] ?? "neutral"}>{t(STATE_LABELS[s] ?? STATE_LABELS.WAITING)}</Badge>;
              },
            },
            {
              key: "rows",
              header: t("runDetail.tables.rows"),
              cell: (table) => formatCount(table.rows, language),
              align: "right",
              className: "whitespace-nowrap tabular-nums",
            },
            {
              key: "rate",
              header: t("runDetail.tables.rate"),
              cell: (table) =>
                t("runDetail.perSecond", { rate: formatCount(Math.round(table.rowsPerSecond ?? 0), language) }),
              align: "right",
              className: "whitespace-nowrap tabular-nums",
            },
            {
              key: "failed",
              header: t("runDetail.tables.failedBatches"),
              cell: (table) =>
                (table.failedBatches ?? 0) > 0 ? (
                  <span className="text-danger">{formatCount(table.failedBatches, language)}</span>
                ) : (
                  "0"
                ),
              align: "right",
              className: "whitespace-nowrap tabular-nums",
            },
            {
              key: "error",
              header: t("runDetail.tables.lastError"),
              className: "max-w-80",
              cell: (table) =>
                table.errorCode || table.errorMessage ? (
                  <span className="line-clamp-2 text-danger">
                    {table.errorCode ? <span className="font-mono text-xs">{table.errorCode}</span> : null}{" "}
                    {table.errorMessage}
                  </span>
                ) : (
                  ""
                ),
            },
          ]}
        />
      </Card>
      {chosen ? (
        <TableDetail
          table={chosen}
          schemas={(schemas.data ?? []).filter((schema) => schema.table === chosen.table)}
          loading={schemas.isPending}
        />
      ) : (
        <p className="text-sm text-fg-muted">{t("runDetail.tables.choose")}</p>
      )}
    </div>
  );
}

/** A table: its figures and the schemas the run registered for it at each source and sink. */
function TableDetail({ table, schemas, loading }: { table: TableMetrics; schemas: TableSchema[]; loading: boolean }) {
  const t = useT();
  const language = usePreferences((s) => s.language);
  const state = (table.state ?? "WAITING") as TableState;
  return (
    <Card title={t("runDetail.tables.detail", { table: table.table ?? "", node: table.node ?? "" })}>
      <DescriptionList
        items={[
          {
            label: t("runDetail.tables.state"),
            value: (
              <Badge tone={STATE_TONES[state] ?? "neutral"}>{t(STATE_LABELS[state] ?? STATE_LABELS.WAITING)}</Badge>
            ),
          },
          { label: t("runDetail.tables.rows"), value: formatCount(table.rows, language) },
          { label: t("runDetail.tables.failedBatches"), value: formatCount(table.failedBatches, language) },
          ...(table.errorCode || table.errorMessage
            ? [
                {
                  label: t("runDetail.tables.lastError"),
                  value: (
                    <span className="text-danger">
                      {table.errorCode ? <span className="font-mono text-xs">{table.errorCode}</span> : null}{" "}
                      {table.errorMessage}
                    </span>
                  ),
                },
              ]
            : []),
        ]}
      />
      <h3 className="mb-2 mt-4 text-sm font-medium text-fg">{t("runDetail.tables.schemas")}</h3>
      {loading ? (
        <LoadingPanel className="min-h-24" />
      ) : schemas.length === 0 ? (
        <p className="text-sm text-fg-muted">{t("runDetail.tables.noSchema")}</p>
      ) : (
        <div className="grid items-start gap-4 lg:grid-cols-2">
          {schemas.map((schema) => (
            <section key={`${schema.node}/${schema.side}`} aria-label={`${schema.node} ${schema.table}`}>
              <div className="mb-2 flex flex-wrap items-center gap-2 text-sm">
                <span className="font-mono text-fg">{schema.node}</span>
                <Badge tone={schema.side === "SOURCE" ? "info" : "primary"}>
                  {t(schema.side === "SOURCE" ? "runDetail.tables.source" : "runDetail.tables.sink")}
                </Badge>
                <span className="text-fg-muted">{t("runDetail.tables.version", { version: schema.version ?? 0 })}</span>
                <span className="font-mono text-xs text-fg-subtle">{(schema.fingerprint ?? "").slice(0, 12)}</span>
              </div>
              <Table
                caption={t("runDetail.tables.columnsOf", { node: schema.node ?? "", table: schema.table ?? "" })}
                rows={schema.columns ?? []}
                rowKey={(column, index) => column.name ?? String(index)}
                columns={[
                  {
                    key: "name",
                    header: t("runDetail.tables.column"),
                    cell: (column) => (
                      <span className="font-mono">
                        {column.name}
                        {(schema.primaryKey ?? []).includes(column.name ?? "") ? (
                          <span className="ml-1 text-xs text-fg-subtle">{t("runDetail.tables.key")}</span>
                        ) : null}
                      </span>
                    ),
                  },
                  {
                    key: "type",
                    header: t("runDetail.tables.type"),
                    cell: (column) => (
                      <span className="font-mono text-xs">
                        {column.type}
                        {column.nullable === false ? " NOT NULL" : ""}
                      </span>
                    ),
                  },
                  {
                    key: "comment",
                    header: "",
                    cell: (column) => <span className="text-fg-muted">{column.comment}</span>,
                  },
                ]}
              />
            </section>
          ))}
        </div>
      )}
    </Card>
  );
}
