/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import type { components } from "@pipeforge/client";
import { useLayoutEffect, useMemo, useRef, useState, type PointerEvent as ReactPointerEvent } from "react";
import { useT } from "@/i18n";
import { CommitInput } from "./CommitInput";
import { Badge, type BadgeTone, Button, cx, DropdownMenu, Empty, IconButton, RowButton, SegmentedControl } from "@/ui";
import {
  applyCase,
  compatibility,
  deriveRows,
  findColumn,
  freeName,
  inputStates,
  rulesOf,
  scopeOptions,
  withPlan,
  type Compatibility,
  type MappingRow,
  type RowSource,
  type SchemaColumn,
} from "./model";
import {
  addEntry,
  readMapper,
  removeEntry,
  setEntry,
  setOption,
  setPerTable,
  type MapperOptions,
  type MappingEntry,
  type TableSettings,
} from "./yamlEdit";
import { RulesPanel } from "./RulesPanel";

type PlanNode = components["schemas"]["Node"];

const COMPAT_TONES: Record<Compatibility, BadgeTone> = {
  same: "success",
  widens: "success",
  narrows: "warning",
  converts: "info",
};

interface Line {
  key: string;
  x1: number;
  y1: number;
  x2: number;
  y2: number;
}

/**
 * The mapping of one field mapper: its input columns on the left, its output columns on the
 * right, joined by lines. Changes are written back into the YAML of the job with small edits, so
 * comments and formatting stay as they are; the plan then shows the new output schema.
 */
export function MappingEditor({
  source,
  nodeId,
  node,
  stale,
  onChange,
}: {
  source: string;
  nodeId: string;
  node: PlanNode | undefined;
  stale: boolean;
  onChange: (source: string) => void;
}) {
  const t = useT();
  const options = useMemo(() => readMapper(source, nodeId), [source, nodeId]);
  const tables = node?.inputTables ?? [];
  const [tableIndex, setTableIndex] = useState(0);
  const input = tables[Math.min(tableIndex, Math.max(0, tables.length - 1))];
  const tableName = input?.id;
  const columns: SchemaColumn[] = useMemo(
    () => (input?.columns ?? []).map((c) => ({ name: c.name ?? "", type: c.type ?? "", nullable: c.nullable })),
    [input],
  );
  const output = node?.outputTables?.find((o) => o.id === input?.id);
  const [view, setView] = useState<"columns" | "rules">("columns");
  const [chosenScope, setChosenScope] = useState<"all" | "table" | null>(null);
  const own = options && tableName ? options.perTable[tableName] : undefined;
  // a table with settings of its own is edited there unless all tables are chosen
  const scope = chosenScope ?? (own ? "table" : "all");
  const effective = useMemo(
    () => (options ? (scope === "table" ? scopeOptions(options, tableName) : options) : null),
    [options, scope, tableName],
  );
  const rows = useMemo(
    () => (effective ? withPlan(deriveRows(effective, columns), output?.columns, effective) : []),
    [effective, columns, output],
  );
  const states = useMemo(
    () => (effective ? inputStates(effective, columns, rows) : new Map()),
    [effective, columns, rows],
  );
  const [ruleFilter, setRuleFilter] = useState<string>("");
  const ruleNames = rulesOf(rows);
  const shown = ruleFilter ? rows.filter((r) => r.rule === ruleFilter) : rows;
  const [selected, setSelected] = useState<string | null>(null);
  const row = rows.find((r) => r.name === selected) ?? null;

  if (!options || !effective) return null;
  if (!node) {
    return <Empty icon="code" title={t("mapping.needsPlan")} />;
  }
  if (!input) {
    return <Empty icon="code" title={t("mapping.noTables")} />;
  }

  const typeOf = (name: string) => output?.columns?.find((c) => c.name === name)?.type;
  const apply = (change: (text: string) => string, select?: string) => {
    const next = change(source);
    if (next !== source) onChange(next);
    if (select !== undefined) setSelected(select);
  };

  /**
   * Writes the entries, drop and others of the scope: the node's, or those of the table in
   * per-table, which start from the node's when the table has none of its own.
   */
  const writer = {
    entries: (entries: MappingEntry[]) => (text: string) =>
      scope === "all" ? replaceEntries(text, nodeId, options.entries, entries) : writeOwn(text, { mapping: entries }),
    drop: (drop: string[]) => (text: string) =>
      scope === "all" ? setOption(text, nodeId, "drop", drop) : writeOwn(text, { drop }),
    others: (others: "keep" | "drop") => (text: string) =>
      scope === "all"
        ? setOption(text, nodeId, "others", others === "keep" ? undefined : others)
        : writeOwn(text, { others }),
  };
  function writeOwn(text: string, change: TableSettings): string {
    const base: TableSettings = own ?? {};
    const next: TableSettings = {
      mapping: base.mapping ?? (change.mapping ? undefined : effective?.entries),
      drop: base.drop ?? (change.drop ? undefined : effective?.drop),
      others: base.others,
      ...change,
    };
    if (next.mapping && next.mapping.length === 0 && !change.mapping) delete next.mapping;
    return setPerTable(text, nodeId, { ...options!.perTable, [tableName ?? ""]: next });
  }

  /** The entry a row stands for: its own, or a new one that takes the kept column. */
  const entryOf = (r: MappingRow): MappingEntry =>
    r.entry !== null ? { ...effective.entries[r.entry] } : { from: r.input };
  const commit = (r: MappingRow, change: Partial<MappingEntry>) => {
    const entry: MappingEntry = { ...entryOf(r), ...change };
    for (const key of Object.keys(entry) as (keyof MappingEntry)[]) {
      if (entry[key] === undefined || (entry[key] === "" && key !== "value")) delete entry[key];
    }
    const name = entry.to ?? applyCase(effective.nameCase, entry.from ?? r.name);
    const entries =
      r.entry !== null ? effective.entries.map((e, i) => (i === r.entry ? entry : e)) : [...effective.entries, entry];
    apply(writer.entries(entries), name);
  };

  const connect = (from: string, target: string) => {
    if (target === "new") {
      const kept = states.get(from) === "kept";
      const name = kept ? applyCase(effective.nameCase, from) : freeName(rows, applyCase(effective.nameCase, from));
      apply(writer.entries([...effective.entries, kept ? { from } : { from, to: name }]), name);
      return;
    }
    const r = rows.find((x) => x.name === target);
    if (!r || r.input === from || r.added) return;
    if (r.entry !== null) {
      const entry = { ...effective.entries[r.entry], from, to: effective.entries[r.entry]?.to ?? r.name };
      delete entry.expr;
      delete entry.value;
      apply(writer.entries(effective.entries.map((e, i) => (i === r.entry ? entry : e))), r.name);
    } else {
      const replaced = r.input;
      apply(
        (text) =>
          writer.drop([...effective.drop, ...(replaced ? [replaced] : [])])(
            writer.entries([...effective.entries, { from, to: r.name }])(text),
          ),
        r.name,
      );
    }
  };

  const setDrop = (column: string, drop: boolean) =>
    apply(
      writer.drop(
        drop ? [...effective.drop, column] : effective.drop.filter((d) => findColumn(columns, d)?.name !== column),
      ),
    );

  return (
    <div className="flex h-full min-h-0 flex-col">
      <div className="flex flex-wrap items-center gap-3 border-b border-border px-4 py-2">
        <SegmentedControl
          label={t("mapping.view")}
          value={view}
          onChange={(id) => setView(id as "columns" | "rules")}
          segments={[
            { id: "columns", label: t("mapping.views.columns") },
            {
              id: "rules",
              label:
                options.rules.length > 0
                  ? t("mapping.views.rulesCount", { count: options.rules.length })
                  : t("mapping.views.rules"),
            },
          ]}
        />
        {tables.length > 1 ? (
          <SegmentedControl
            label={t("mapping.table")}
            value={String(tableIndex)}
            onChange={(id) => {
              setTableIndex(Number(id));
              setChosenScope(null);
              setSelected(null);
            }}
            segments={tables.map((table, i) => ({ id: String(i), label: table.id ?? String(i) }))}
          />
        ) : null}
        {view === "columns" ? (
          <>
            {tables.length > 1 || own ? (
              <div className="flex items-center gap-2">
                <span className="text-xs text-fg-muted">{t("mapping.scope")}</span>
                <SegmentedControl
                  label={t("mapping.scope")}
                  value={scope}
                  onChange={(id) => setChosenScope(id as "all" | "table")}
                  segments={[
                    { id: "all", label: t("mapping.scopes.all") },
                    { id: "table", label: t("mapping.scopes.table", { table: tableName ?? "" }) },
                  ]}
                />
              </div>
            ) : null}
            <div className="flex items-center gap-2">
              <span className="text-xs text-fg-muted">{t("mapping.others")}</span>
              <SegmentedControl
                label={t("mapping.others")}
                value={effective.others}
                onChange={(value) => apply(writer.others(value as "keep" | "drop"))}
                segments={[
                  { id: "keep", label: t("mapping.othersKeep") },
                  { id: "drop", label: t("mapping.othersDrop") },
                ]}
              />
            </div>
            <div className="flex items-center gap-2">
              <span className="text-xs text-fg-muted">{t("mapping.nameCase")}</span>
              <SegmentedControl
                label={t("mapping.nameCase")}
                value={options.nameCase}
                onChange={(value) =>
                  apply((text) => setOption(text, nodeId, "name-case", value === "keep" ? undefined : value))
                }
                segments={(["keep", "lower", "upper", "snake", "camel"] as const).map((id) => ({
                  id,
                  label: t(`mapping.cases.${id}`),
                }))}
              />
            </div>
            <div className="flex items-center gap-2">
              <span className="text-xs text-fg-muted">{t("mapping.order")}</span>
              <SegmentedControl
                label={t("mapping.order")}
                value={options.order}
                onChange={(value) =>
                  apply((text) => setOption(text, nodeId, "order", value === "source" ? undefined : value))
                }
                segments={[
                  { id: "source", label: t("mapping.orders.source") },
                  { id: "mapping", label: t("mapping.orders.mapping") },
                ]}
              />
            </div>
            {ruleNames.length > 0 ? (
              <DropdownMenu
                label={t("mapping.ruleFilter")}
                align="start"
                value={ruleFilter}
                items={[
                  { id: "", label: t("mapping.allRules") },
                  ...ruleNames.map((rule) => ({ id: rule, label: rule })),
                ]}
                onSelect={setRuleFilter}
                trigger={(props) => (
                  <Button {...props} size="sm" icon="search">
                    {ruleFilter ? t("mapping.madeBy", { rule: ruleFilter }) : t("mapping.ruleFilter")}
                  </Button>
                )}
              />
            ) : null}
          </>
        ) : null}
        {stale ? <Badge tone="warning">{t("mapping.stale")}</Badge> : null}
      </div>
      {view === "rules" ? (
        <div className="min-h-0 flex-1 overflow-auto p-4">
          <RulesPanel
            options={options}
            nodeId={nodeId}
            tables={tables.map((table) => table.id ?? "")}
            apply={(change) => apply(change)}
          />
        </div>
      ) : (
        <div className="grid min-h-0 flex-1 gap-4 overflow-auto p-4 lg:grid-cols-[minmax(0,3fr)_minmax(0,2fr)]">
          <Connections
            columns={columns}
            rows={shown}
            states={states}
            typeOf={typeOf}
            selected={selected}
            onSelect={setSelected}
            onConnect={connect}
            onDrop={setDrop}
          />
          {row?.added ? (
            <p className="text-sm text-fg-muted">{t("mapping.addedRow", { name: row.name })}</p>
          ) : row ? (
            <div className="space-y-3">
              {row.rule && row.entry === null ? (
                <p className="text-xs text-fg-muted">{t("mapping.madeByRule", { rule: row.rule })}</p>
              ) : null}
              <Details
                key={row.name}
                row={row}
                options={effective}
                columns={columns}
                outputType={typeOf(row.name)}
                onCommit={(change) => commit(row, change)}
                onRemove={() =>
                  row.entry !== null
                    ? apply(writer.entries(effective.entries.filter((_, i) => i !== row.entry)), "")
                    : row.input && setDrop(row.input, true)
                }
              />
            </div>
          ) : (
            <p className="text-sm text-fg-muted">{t("mapping.chooseRow")}</p>
          )}
        </div>
      )}
      {view === "columns" ? (
        <div className="flex items-center justify-between gap-2 border-t border-border px-4 py-2 text-xs text-fg-muted">
          <span>{t("mapping.dragHint")}</span>
          <Button
            size="sm"
            icon="plus"
            onClick={() => {
              const name = freeName(rows, "new_column");
              apply(writer.entries([...effective.entries, { value: "", to: name }]), name);
            }}
          >
            {t("mapping.addColumn")}
          </Button>
        </div>
      ) : null}
    </div>
  );
}

/**
 * The node's mapping list as {@code next}: an entry changed, added or removed with the small edits
 * that keep the style and comments of the others.
 */
function replaceEntries(text: string, nodeId: string, before: MappingEntry[], next: MappingEntry[]): string {
  if (next.length === before.length + 1 && before.every((e, i) => e === next[i])) {
    return addEntry(text, nodeId, next[next.length - 1] ?? {});
  }
  if (next.length === before.length - 1) {
    const removed = before.findIndex((e, i) => e !== next[i]);
    return removeEntry(text, nodeId, removed < 0 ? before.length - 1 : removed);
  }
  if (next.length === before.length) {
    let out = text;
    next.forEach((entry, i) => {
      if (entry !== before[i]) out = setEntry(out, nodeId, i, entry);
    });
    return out;
  }
  return text;
}

/** The two columns of the mapping and the lines between them; input columns are dragged onto outputs. */
function Connections({
  columns,
  rows,
  states,
  typeOf,
  selected,
  onSelect,
  onConnect,
  onDrop,
}: {
  columns: SchemaColumn[];
  rows: MappingRow[];
  states: Map<string, string>;
  typeOf: (name: string) => string | undefined;
  selected: string | null;
  onSelect: (name: string) => void;
  onConnect: (from: string, target: string) => void;
  onDrop: (column: string, drop: boolean) => void;
}) {
  const t = useT();
  const area = useRef<HTMLDivElement>(null);
  const [lines, setLines] = useState<Line[]>([]);
  const [drag, setDrag] = useState<{ from: string; x1: number; y1: number; x2: number; y2: number } | null>(null);

  useLayoutEffect(() => {
    const element = area.current;
    if (!element) return;
    const measure = () => {
      const box = element.getBoundingClientRect();
      const next: Line[] = [];
      for (const r of rows) {
        if (!r.input) continue;
        const left = element.querySelector<HTMLElement>(`[data-input="${escape(r.input)}"]`);
        const right = element.querySelector<HTMLElement>(`[data-output="${escape(r.name)}"]`);
        if (!left || !right) continue;
        const a = left.getBoundingClientRect();
        const b = right.getBoundingClientRect();
        next.push({
          key: `${r.input}->${r.name}`,
          x1: a.right - box.left,
          y1: a.top + a.height / 2 - box.top,
          x2: b.left - box.left,
          y2: b.top + b.height / 2 - box.top,
        });
      }
      setLines(next);
    };
    measure();
    const observer = typeof ResizeObserver === "undefined" ? null : new ResizeObserver(measure);
    observer?.observe(element);
    return () => observer?.disconnect();
  }, [rows, columns]);

  const startDrag = (e: ReactPointerEvent<HTMLElement>, from: string) => {
    const element = area.current;
    if (!element || e.button !== 0) return;
    e.preventDefault();
    const box = element.getBoundingClientRect();
    const item = e.currentTarget.getBoundingClientRect();
    const x1 = item.right - box.left;
    const y1 = item.top + item.height / 2 - box.top;
    setDrag({ from, x1, y1, x2: e.clientX - box.left, y2: e.clientY - box.top });
    const scroller = scrollParent(element);
    const move = (event: PointerEvent) => {
      // near the top or the bottom of the list, scroll it so that every column can be reached
      if (scroller) {
        const edges = scroller.getBoundingClientRect();
        if (event.clientY < edges.top + EDGE) scroller.scrollBy(0, -STEP);
        else if (event.clientY > edges.bottom - EDGE) scroller.scrollBy(0, STEP);
      }
      const now = element.getBoundingClientRect();
      setDrag((d) => (d ? { ...d, x2: event.clientX - now.left, y2: event.clientY - now.top } : d));
    };
    const up = (event: PointerEvent) => {
      window.removeEventListener("pointermove", move);
      window.removeEventListener("pointerup", up);
      setDrag(null);
      const target = document.elementFromPoint?.(event.clientX, event.clientY)?.closest<HTMLElement>("[data-target]");
      if (target?.dataset.target) onConnect(from, target.dataset.target);
    };
    window.addEventListener("pointermove", move);
    window.addEventListener("pointerup", up);
  };

  return (
    <div ref={area} className="relative grid grid-cols-[minmax(0,1fr)_3rem_minmax(0,1fr)] items-start">
      <section aria-label={t("mapping.inputs")}>
        <h3 className="mb-2 text-xs font-medium text-fg-muted">{t("mapping.inputs")}</h3>
        <ul className="space-y-1.5">
          {columns.map((column) => {
            const state = states.get(column.name) ?? "unused";
            const dropped = state === "dropped";
            return (
              <li
                key={column.name}
                data-input={column.name}
                onPointerDown={(e) => startDrag(e, column.name)}
                className={cx(
                  "flex h-9 cursor-grab touch-none select-none items-center gap-2 rounded-control border px-2 text-sm",
                  "transition-colors duration-fast ease-out",
                  dropped
                    ? "border-dashed border-border text-fg-subtle"
                    : "border-border bg-surface hover:border-primary",
                )}
              >
                <span className={cx("min-w-0 flex-1 truncate font-mono", dropped && "line-through")}>
                  {column.name}
                </span>
                <span className="truncate font-mono text-xs text-fg-muted">{column.type}</span>
                <span className="sr-only">{t(`mapping.states.${state as "kept"}`)}</span>
                <IconButton
                  size="sm"
                  icon={dropped ? "undo" : "trash"}
                  label={t(dropped ? "mapping.restore" : "mapping.drop", { column: column.name })}
                  onPointerDown={(e) => e.stopPropagation()}
                  onClick={() => onDrop(column.name, !dropped)}
                />
              </li>
            );
          })}
        </ul>
      </section>
      <svg aria-hidden="true" className="pointer-events-none absolute inset-0 h-full w-full overflow-visible">
        {lines.map((line) => (
          <path
            key={line.key}
            d={curve(line)}
            className={cx(
              "fill-none stroke-[1.5] transition-colors duration-fast ease-out",
              line.key.endsWith(`->${selected}`) ? "stroke-primary" : "stroke-fg-subtle",
            )}
          />
        ))}
        {drag ? <path d={curve(drag)} className="fill-none stroke-primary stroke-2 [stroke-dasharray:4_3]" /> : null}
      </svg>
      <div />
      <section aria-label={t("mapping.outputs")}>
        <h3 className="mb-2 text-xs font-medium text-fg-muted">{t("mapping.outputs")}</h3>
        <ul className="space-y-1.5">
          {rows.map((r) => (
            <li key={`${r.entry ?? "k"}-${r.name}`}>
              <RowButton
                data-output={r.name}
                data-target={r.name}
                selected={selected === r.name}
                highlighted={drag !== null}
                aria-label={t("mapping.rowLabel", { name: r.name, type: typeOf(r.name) ?? r.type ?? "?" })}
                onClick={() => onSelect(r.name)}
              >
                <RowSummary row={r} type={typeOf(r.name)} columns={columns} />
              </RowButton>
            </li>
          ))}
          <li>
            <div
              data-target="new"
              className={cx(
                "flex h-9 items-center justify-center rounded-control border border-dashed text-xs text-fg-muted",
                drag ? "border-primary text-fg" : "border-border",
              )}
            >
              {t("mapping.newColumn")}
            </div>
          </li>
        </ul>
      </section>
    </div>
  );
}

/** How close to the edge of the list the pointer scrolls it while dragging, and by how much. */
const EDGE = 32;
const STEP = 16;

/** The nearest ancestor that scrolls vertically. */
function scrollParent(element: HTMLElement): HTMLElement | null {
  for (let node = element.parentElement; node; node = node.parentElement) {
    const overflow = getComputedStyle(node).overflowY;
    if ((overflow === "auto" || overflow === "scroll") && node.scrollHeight > node.clientHeight) return node;
  }
  return null;
}

/** A value for an attribute selector. */
function escape(value: string): string {
  return typeof CSS !== "undefined" && CSS.escape ? CSS.escape(value) : value.replace(/["\\]/g, "\\$&");
}

function curve(line: { x1: number; y1: number; x2: number; y2: number }): string {
  const mid = (line.x1 + line.x2) / 2;
  return `M ${line.x1} ${line.y1} C ${mid} ${line.y1}, ${mid} ${line.y2}, ${line.x2} ${line.y2}`;
}

function RowSummary({ row, type, columns }: { row: MappingRow; type: string | undefined; columns: SchemaColumn[] }) {
  const t = useT();
  const input = row.input ? findColumn(columns, row.input) : undefined;
  const compat = row.type && input ? compatibility(input.type, row.type) : null;
  const badges = [
    row.missing ? (
      <Badge key="missing" tone="danger">
        {t("mapping.missing", { column: row.missing })}
      </Badge>
    ) : null,
    row.source !== "column" && !row.added ? (
      <Badge key="source" tone="info">
        {t(`mapping.sources.${row.source}`)}
      </Badge>
    ) : null,
    // a rule or add-columns made it: the short name, the whole rule is in the filter
    row.rule && (row.rule.startsWith("rules[") || row.added) ? (
      <Badge key="rule" tone="primary">
        {row.added ? "add-columns" : row.rule.slice(0, row.rule.indexOf(":"))}
      </Badge>
    ) : null,
    compat && compat !== "same" ? (
      <Badge key="compat" tone={COMPAT_TONES[compat]}>
        {t(`mapping.compat.${compat}`)}
      </Badge>
    ) : null,
  ].filter(Boolean);
  return (
    <>
      <span className="flex min-w-0 flex-1 flex-col gap-1">
        <span className="truncate font-mono">{row.name}</span>
        {badges.length > 0 ? <span className="flex flex-wrap gap-1">{badges}</span> : null}
      </span>
      <span className="shrink-0 font-mono text-xs text-fg-muted">{type ?? row.type ?? "—"}</span>
    </>
  );
}

/** The fields of one output column. */
function Details({
  row,
  options,
  columns,
  outputType,
  onCommit,
  onRemove,
}: {
  row: MappingRow;
  options: MapperOptions;
  columns: SchemaColumn[];
  outputType: string | undefined;
  onCommit: (change: Partial<MappingEntry>) => void;
  onRemove: () => void;
}) {
  const t = useT();
  const entry: MappingEntry = row.entry !== null ? (options.entries[row.entry] ?? {}) : { from: row.input };
  const input = row.input ? findColumn(columns, row.input) : undefined;
  const compat = entry.type && input ? compatibility(input.type, entry.type) : null;
  const setSource = (source: RowSource) => {
    if (source === row.source) return;
    if (source === "constant") onCommit({ value: "", expr: undefined, from: undefined, to: row.name });
    else if (source === "expression") {
      onCommit({ expr: row.input ? row.input : "NULL", value: undefined, to: row.name });
    } else {
      const first = row.input ?? columns[0]?.name;
      onCommit({ from: first, expr: undefined, value: undefined, to: row.name });
    }
  };
  return (
    <section aria-label={t("mapping.details", { name: row.name })} className="space-y-3">
      <h3 className="font-mono text-sm font-semibold text-fg">{row.name}</h3>
      <CommitInput label={t("mapping.name")} value={row.name} mono onCommit={(to) => to && onCommit({ to })} />
      <SegmentedControl
        label={t("mapping.source")}
        value={row.source}
        onChange={(id) => setSource(id as RowSource)}
        segments={(["column", "expression", "constant"] as const).map((id) => ({
          id,
          label: t(`mapping.sources.${id}`),
        }))}
      />
      {row.source === "column" ? (
        <div className="flex items-center gap-2 text-sm">
          <span className="text-xs font-medium text-fg-muted">{t("mapping.inputColumn")}</span>
          <DropdownMenu
            label={t("mapping.inputColumn")}
            align="start"
            value={row.input}
            items={columns.map((c) => ({ id: c.name, label: c.name }))}
            onSelect={(from) => onCommit({ from, to: row.name })}
            trigger={(props) => (
              <Button {...props} size="sm" className="font-mono">
                {row.input ?? row.missing ?? "—"}
              </Button>
            )}
          />
        </div>
      ) : row.source === "expression" ? (
        <CommitInput
          label={t("mapping.expression")}
          value={entry.expr ?? ""}
          mono
          onCommit={(expr) => onCommit({ expr: expr || "NULL" })}
        />
      ) : (
        <CommitInput
          label={t("mapping.value")}
          value={entry.value ?? ""}
          mono
          onCommit={(value) => onCommit({ value })}
        />
      )}
      <div className="flex items-end gap-2">
        <div className="min-w-0 flex-1">
          <CommitInput
            label={t("mapping.type")}
            value={entry.type ?? ""}
            mono
            placeholder={outputType ? t("mapping.typeHint", { type: outputType }) : undefined}
            onCommit={(type) => onCommit({ type: type || undefined })}
          />
        </div>
        {compat ? <Badge tone={COMPAT_TONES[compat]}>{t(`mapping.compat.${compat}`)}</Badge> : null}
      </div>
      <SegmentedControl
        label={t("mapping.nullable")}
        value={entry.nullable === undefined ? "derived" : entry.nullable ? "yes" : "no"}
        onChange={(id) => onCommit({ nullable: id === "derived" ? undefined : id === "yes" })}
        segments={(["derived", "yes", "no"] as const).map((id) => ({ id, label: t(`mapping.nullability.${id}`) }))}
      />
      <CommitInput
        label={t("mapping.default")}
        value={entry.default ?? ""}
        mono
        onCommit={(value) => onCommit({ default: value || undefined })}
      />
      <CommitInput
        label={t("mapping.comment")}
        value={entry.comment ?? ""}
        onCommit={(comment) => onCommit({ comment: comment || undefined })}
      />
      <Button size="sm" variant="danger" icon="trash" onClick={onRemove}>
        {t(row.entry !== null ? "mapping.remove" : "mapping.dropColumn")}
      </Button>
    </section>
  );
}
