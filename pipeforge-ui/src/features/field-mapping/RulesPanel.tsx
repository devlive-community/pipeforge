/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import { useT } from "@/i18n";
import { Badge, Button, IconButton, SegmentedControl } from "@/ui";
import { CommitInput } from "./CommitInput";
import {
  RULE_KEYS,
  setAddColumns,
  setPerTable,
  setRules,
  type MapperOptions,
  type MappingRule,
  type TableSettings,
} from "./yamlEdit";

/** The conditions of a rule, and what it does. */
const CONDITIONS = ["match-table", "match-column", "match-type", "match-logical"] as const;

/** A rule in a sentence, as the list shows it when its fields are closed. */
export function ruleSummary(rule: MappingRule): string {
  const when = CONDITIONS.filter((key) => rule[key]).map((key) => `${key} ${rule[key]}`);
  const then = [
    rule.to ? `to ${rule.to}` : "",
    rule.type ? `type ${rule.type}` : "",
    rule.drop === "true" ? "drop" : "",
  ].filter(Boolean);
  return `${when.join(", ") || "—"} → ${then.join(", ") || "—"}`;
}

/** Moves item {@code index} of {@code list} by {@code by} places. */
export function moved<T>(list: T[], index: number, by: number): T[] {
  const target = index + by;
  if (target < 0 || target >= list.length) return list;
  const out = [...list];
  const [item] = out.splice(index, 1);
  out.splice(target, 0, item as T);
  return out;
}

/**
 * The rules of a field mapper for many tables (design 08, section 9.3): the rules in order, the
 * columns every table gets, and the tables with settings of their own. Every change is written back
 * into the YAML; the plan then shows what the rules made of each table in the columns view.
 */
export function RulesPanel({
  options,
  nodeId,
  tables,
  apply,
}: {
  options: MapperOptions;
  nodeId: string;
  tables: string[];
  apply: (change: (text: string) => string) => void;
}) {
  const t = useT();
  const writeRules = (rules: MappingRule[]) => apply((text) => setRules(text, nodeId, rules));
  const writeColumns = (columns: [string, string][]) => apply((text) => setAddColumns(text, nodeId, columns));
  const writeTables = (perTable: Record<string, TableSettings>) => apply((text) => setPerTable(text, nodeId, perTable));
  const changeRule = (index: number, change: Partial<MappingRule>) => {
    const rules = options.rules.map((rule, i) => {
      if (i !== index) return rule;
      const next: MappingRule = { ...rule, ...change };
      for (const key of RULE_KEYS) if (next[key] === undefined || next[key] === "") delete next[key];
      return next;
    });
    writeRules(rules);
  };
  return (
    <div className="space-y-6">
      <section aria-label={t("mapping.rules.title")} className="space-y-3">
        <div className="flex items-center justify-between gap-2">
          <div>
            <h3 className="text-sm font-semibold text-fg">{t("mapping.rules.title")}</h3>
            <p className="text-xs text-fg-muted">{t("mapping.rules.hint")}</p>
          </div>
          <Button
            size="sm"
            icon="plus"
            onClick={() => writeRules([...options.rules, { "match-column": "^(.*)$", to: "${1}" }])}
          >
            {t("mapping.rules.add")}
          </Button>
        </div>
        {options.rules.length === 0 ? <p className="text-sm text-fg-muted">{t("mapping.rules.none")}</p> : null}
        <ol className="space-y-3">
          {options.rules.map((rule, index) => (
            <li
              key={index}
              aria-label={t("mapping.rules.rule", { index: index + 1 })}
              className="rounded-card border border-border bg-surface p-3"
            >
              <div className="mb-2 flex items-center gap-2">
                <Badge tone="primary">{`rules[${index + 1}]`}</Badge>
                <span className="min-w-0 flex-1 truncate font-mono text-xs text-fg-muted">{ruleSummary(rule)}</span>
                <IconButton
                  icon="arrow-up"
                  label={t("mapping.rules.up", { index: index + 1 })}
                  disabled={index === 0}
                  onClick={() => writeRules(moved(options.rules, index, -1))}
                />
                <IconButton
                  icon="arrow-down"
                  label={t("mapping.rules.down", { index: index + 1 })}
                  disabled={index === options.rules.length - 1}
                  onClick={() => writeRules(moved(options.rules, index, 1))}
                />
                <IconButton
                  icon="trash"
                  label={t("mapping.rules.remove", { index: index + 1 })}
                  onClick={() => writeRules(options.rules.filter((_, i) => i !== index))}
                />
              </div>
              <div className="grid gap-2 sm:grid-cols-2">
                {CONDITIONS.map((key) => (
                  <CommitInput
                    key={key}
                    label={key}
                    mono
                    value={rule[key] ?? ""}
                    placeholder={t(`mapping.rules.placeholders.${key}`)}
                    onCommit={(value) => changeRule(index, { [key]: value })}
                  />
                ))}
              </div>
              <div className="mt-2 grid items-end gap-2 sm:grid-cols-[1fr_1fr_auto]">
                <CommitInput
                  label="to"
                  mono
                  value={rule.to ?? ""}
                  placeholder="${1}_flag"
                  onCommit={(to) => changeRule(index, { to, drop: undefined })}
                />
                <CommitInput
                  label="type"
                  mono
                  value={rule.type ?? ""}
                  placeholder="BOOLEAN"
                  onCommit={(type) => changeRule(index, { type, drop: undefined })}
                />
                <SegmentedControl
                  label={t("mapping.rules.action", { index: index + 1 })}
                  value={rule.drop === "true" ? "drop" : "keep"}
                  onChange={(id) =>
                    changeRule(
                      index,
                      id === "drop" ? { drop: "true", to: undefined, type: undefined } : { drop: undefined },
                    )
                  }
                  segments={[
                    { id: "keep", label: t("mapping.rules.keep") },
                    { id: "drop", label: t("mapping.rules.drop") },
                  ]}
                />
              </div>
            </li>
          ))}
        </ol>
      </section>

      <section aria-label={t("mapping.added.title")} className="space-y-3">
        <div className="flex items-center justify-between gap-2">
          <div>
            <h3 className="text-sm font-semibold text-fg">{t("mapping.added.title")}</h3>
            <p className="text-xs text-fg-muted">{t("mapping.added.hint")}</p>
          </div>
          <Button
            size="sm"
            icon="plus"
            onClick={() => {
              const taken = new Set(options.addColumns.map(([name]) => name));
              let name = "_source_table";
              for (let i = 2; taken.has(name); i++) name = `_column_${i}`;
              writeColumns([...options.addColumns, [name, "${table}"]]);
            }}
          >
            {t("mapping.added.add")}
          </Button>
        </div>
        {options.addColumns.length === 0 ? <p className="text-sm text-fg-muted">{t("mapping.added.none")}</p> : null}
        {options.addColumns.map(([name, value], index) => (
          <div key={`${index}-${name}`} className="grid items-end gap-2 sm:grid-cols-[1fr_2fr_auto]">
            <CommitInput
              label={t("mapping.added.name")}
              mono
              value={name}
              onCommit={(next) =>
                writeColumns(options.addColumns.map((c, i): [string, string] => (i === index ? [next, c[1]] : c)))
              }
            />
            <CommitInput
              label={t("mapping.added.value")}
              mono
              value={value}
              onCommit={(next) =>
                writeColumns(options.addColumns.map((c, i): [string, string] => (i === index ? [c[0], next] : c)))
              }
            />
            <IconButton
              icon="trash"
              label={t("mapping.added.remove", { name })}
              onClick={() => writeColumns(options.addColumns.filter((_, i) => i !== index))}
            />
          </div>
        ))}
      </section>

      <section aria-label={t("mapping.perTable.title")} className="space-y-3">
        <div>
          <h3 className="text-sm font-semibold text-fg">{t("mapping.perTable.title")}</h3>
          <p className="text-xs text-fg-muted">{t("mapping.perTable.hint")}</p>
        </div>
        <ul className="space-y-2">
          {[...new Set([...tables, ...Object.keys(options.perTable)])].map((table) => {
            const own = options.perTable[table];
            const known = tables.includes(table);
            return (
              <li
                key={table}
                className="flex flex-wrap items-center gap-2 rounded-control border border-border px-3 py-2 text-sm"
              >
                <span className="font-mono text-fg">{table}</span>
                {!known ? <Badge tone="danger">{t("mapping.perTable.unknown")}</Badge> : null}
                {own ? (
                  <span className="text-fg-muted">
                    {t("mapping.perTable.summary", {
                      entries: own.mapping?.length ?? 0,
                      drops: own.drop?.length ?? 0,
                      others: own.others ?? "—",
                    })}
                  </span>
                ) : (
                  <span className="text-fg-subtle">{t("mapping.perTable.inherits")}</span>
                )}
                {own ? (
                  <Button
                    size="sm"
                    variant="ghost"
                    className="ml-auto"
                    onClick={() => {
                      const rest = { ...options.perTable };
                      delete rest[table];
                      writeTables(rest);
                    }}
                  >
                    {t("mapping.perTable.clear")}
                  </Button>
                ) : null}
              </li>
            );
          })}
        </ul>
      </section>
    </div>
  );
}
