/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import { Document, isMap, isScalar, isSeq, parseDocument, type Node as YamlNode, type Pair, type YAMLMap } from "yaml";

/** One entry of a field mapper's {@code mapping}; every field is optional, as in YAML. */
export interface MappingEntry {
  from?: string;
  to?: string;
  expr?: string;
  value?: string;
  type?: string;
  nullable?: boolean;
  default?: string;
  comment?: string;
}

/** The order the keys of an entry are written in. */
export const ENTRY_KEYS = ["from", "expr", "value", "to", "type", "nullable", "default", "comment"] as const;

/** A rule of {@code rules}: its conditions and what it does, as written (strings). */
export interface MappingRule {
  "match-table"?: string;
  "match-column"?: string;
  "match-type"?: string;
  "match-logical"?: string;
  to?: string;
  type?: string;
  drop?: string;
}

/** The order the keys of a rule are written in. */
export const RULE_KEYS = ["match-table", "match-column", "match-type", "match-logical", "to", "type", "drop"] as const;

/** The settings of one table in {@code per-table}; a key it leaves out is the node's. */
export interface TableSettings {
  mapping?: MappingEntry[];
  drop?: string[];
  others?: "keep" | "drop";
}

/** The options of a field mapper node as written in the job. */
export interface MapperOptions {
  entries: MappingEntry[];
  drop: string[];
  others: "keep" | "drop";
  unmapped: "fail" | "drop";
  nameCase: "keep" | "lower" | "upper" | "snake" | "camel";
  order: "source" | "mapping";
  rules: MappingRule[];
  /** The columns of {@code add-columns}, in order: name and value. */
  addColumns: [string, string][];
  /** {@code per-table}, by qualified table name. */
  perTable: Record<string, TableSettings>;
}

/** Node option keys the editor changes. */
export type OptionKey = "drop" | "others" | "unmapped" | "name-case" | "order";

const PARSE = { uniqueKeys: false } as const;
const FLOW_OUT = { lineWidth: 0, flowCollectionPadding: true } as const;

function scalar(node: unknown): string | undefined {
  if (!isScalar(node) || node.value === null || node.value === undefined) return undefined;
  return String(node.value);
}

/** The node map of {@code nodeId} in the transform list, if it is there. */
const TRANSFORMS = ["transform"];
const ALL_NODES = ["source", "transform", "sink"];

/** The node with `nodeId` in `sections` (each a list or a single node); mappers are transforms. */
function findNode(document: Document.Parsed, nodeId: string, sections = TRANSFORMS): YAMLMap | undefined {
  if (!isMap(document.contents)) return undefined;
  for (const section of sections) {
    const list = document.contents.get(section, true);
    const items = isSeq(list) ? list.items : isMap(list) ? [list] : [];
    const found = items.find((item): item is YAMLMap => isMap(item) && scalar(item.get("id", true)) === nodeId);
    if (found) return found;
  }
  return undefined;
}

function pairOf(map: YAMLMap, key: string): Pair<YamlNode, YamlNode> | undefined {
  return map.items.find((pair) => scalar(pair.key) === key) as Pair<YamlNode, YamlNode> | undefined;
}

function entryOf(node: unknown): MappingEntry {
  const entry: MappingEntry = {};
  if (!isMap(node)) return entry;
  for (const key of ENTRY_KEYS) {
    const value = node.get(key, true);
    if (value === undefined) continue;
    if (key === "nullable") {
      const text = scalar(value);
      if (text === "true" || text === "false") entry.nullable = text === "true";
    } else {
      const text = scalar(value);
      if (text !== undefined) entry[key] = text;
    }
  }
  return entry;
}

function ruleOf(node: unknown): MappingRule {
  const rule: MappingRule = {};
  if (!isMap(node)) return rule;
  for (const key of RULE_KEYS) {
    const text = scalar(node.get(key, true));
    if (text !== undefined) rule[key] = text;
  }
  return rule;
}

function namesOf(node: unknown): string[] {
  if (isSeq(node)) return node.items.map(scalar).filter((d): d is string => !!d);
  const text = scalar(node);
  return text
    ? text
        .split(",")
        .map((d) => d.trim())
        .filter(Boolean)
    : [];
}

function tableSettingsOf(node: unknown): TableSettings {
  const settings: TableSettings = {};
  if (!isMap(node)) return settings;
  const mapping = node.get("mapping", true);
  if (isSeq(mapping)) settings.mapping = mapping.items.map(entryOf);
  if (node.has("drop")) settings.drop = namesOf(node.get("drop", true));
  const others = scalar(node.get("others", true))?.toLowerCase();
  if (others === "keep" || others === "drop") settings.others = others;
  return settings;
}

function choice<T extends string>(map: YAMLMap, key: string, allowed: readonly T[], fallback: T): T {
  const text = scalar(map.get(key, true))?.toLowerCase().replace(/_/g, "-");
  return allowed.find((a) => a === text) ?? fallback;
}

/** Reads the options of field mapper {@code nodeId}; null when the job has no such transform. */
export function readMapper(source: string, nodeId: string): MapperOptions | null {
  const node = findNode(parseDocument(source, PARSE), nodeId);
  if (!node) return null;
  const mapping = node.get("mapping", true);
  const rules = node.get("rules", true);
  const added = node.get("add-columns", true);
  const tables = node.get("per-table", true);
  const perTable: Record<string, TableSettings> = {};
  if (isMap(tables)) {
    for (const pair of tables.items) {
      const name = scalar(pair.key);
      if (name !== undefined) perTable[name] = tableSettingsOf(pair.value);
    }
  }
  return {
    entries: isSeq(mapping) ? mapping.items.map(entryOf) : [],
    drop: namesOf(node.get("drop", true)),
    rules: isSeq(rules) ? rules.items.map(ruleOf) : [],
    addColumns: isMap(added)
      ? added.items
          .map((pair): [string, string] => [scalar(pair.key) ?? "", scalar(pair.value) ?? ""])
          .filter(([name]) => name !== "")
      : [],
    perTable,
    others: choice(node, "others", ["keep", "drop"] as const, "keep"),
    unmapped: choice(node, "unmapped", ["fail", "drop"] as const, "fail"),
    nameCase: choice(node, "name-case", ["keep", "lower", "upper", "snake", "camel"] as const, "keep"),
    order: choice(node, "order", ["source", "mapping"] as const, "source"),
  };
}

// ------------------------------------------------------------------ writing

function plain(entry: MappingEntry): Record<string, string | boolean> {
  const out: Record<string, string | boolean> = {};
  for (const key of ENTRY_KEYS) {
    const value = entry[key];
    if (value !== undefined && value !== "") out[key] = value;
  }
  if (entry.value === "") out.value = "";
  return out;
}

/** {@code value} in flow style on one line, e.g. {@code { from: id, to: order_id }}. */
export function flowText(value: unknown): string {
  const document = new Document(value);
  if (isMap(document.contents) || isSeq(document.contents)) document.contents.flow = true;
  return document.toString(FLOW_OUT).trimEnd();
}

/** A list of plain values on one line: {@code [a, b]}. */
function listText(values: string[]): string {
  return "[" + values.map((v) => flowText(v)).join(", ") + "]";
}

/** {@code value} in block style, its lines after the first indented to {@code column}. */
function blockText(value: unknown, column: number, flowEntries = false): string {
  const document = new Document(value);
  if (flowEntries && isMap(document.contents)) {
    const mapping = document.contents.get("mapping", true);
    if (isSeq(mapping)) {
      for (const item of mapping.items) if (isMap(item)) item.flow = true;
    }
  }
  const lines = document.toString(FLOW_OUT).trimEnd().split("\n");
  return lines.map((line, i) => (i === 0 ? line : " ".repeat(column) + line)).join("\n");
}

function lineStart(source: string, index: number): number {
  return source.lastIndexOf("\n", index - 1) + 1;
}

/** The index just after the end of the line that holds {@code index - 1}. */
function lineEnd(source: string, index: number): number {
  const newline = source.indexOf("\n", Math.max(0, index - 1));
  return newline < 0 ? source.length : newline + 1;
}

function column(source: string, index: number): number {
  return index - lineStart(source, index);
}

/** Where the content of a node ends, without trailing comments and line breaks. */
function contentEnd(node: YamlNode): number {
  if ((isMap(node) || isSeq(node)) && !node.flow && node.items.length > 0) {
    const last = node.items[node.items.length - 1];
    if (isMap(node)) {
      const pair = last as Pair<YamlNode, YamlNode>;
      return contentEnd(pair.value ?? pair.key);
    }
    return contentEnd(last as YamlNode);
  }
  return node.range?.[1] ?? 0;
}

function splice(source: string, from: number, to: number, text: string): string {
  return source.slice(0, from) + text + source.slice(to);
}

/** Inserts lines after the line where {@code index} is, adding a final line break when needed. */
function insertLines(source: string, index: number, lines: string): string {
  const at = lineEnd(source, index);
  const prefix = at === source.length && !source.endsWith("\n") ? "\n" : "";
  return source.slice(0, at) + prefix + lines + "\n" + source.slice(at);
}

/** Removes whole lines from the line of {@code from} to the line of {@code to - 1}. */
function removeLines(source: string, from: number, to: number): string {
  return source.slice(0, lineStart(source, from)) + source.slice(lineEnd(source, to));
}

type Edit = (node: YAMLMap, source: string) => string;

function edit(source: string, nodeId: string, change: Edit, sections = TRANSFORMS): string {
  const document = parseDocument(source, PARSE);
  if (document.errors.length > 0) return source;
  const node = findNode(document, nodeId, sections);
  if (!node) return source;
  const root = document.contents;
  if (node.flow && isMap(root) && !root.flow) {
    const section = sections.find((key) => {
      const item = root.get(key, true);
      return isSeq(item) && item.flow && item.items.includes(node);
    });
    if (section) return change(node, source);
    // a node written as { id: ..., type: ... } is rewritten in block style, once
    const rewritten = blockNode(node, source);
    return edit(rewritten, nodeId, change, sections);
  }
  return change(node, source);
}

/** Rewrites a flow node in block style, keeping its keys and their order. */
function blockNode(node: YAMLMap, source: string): string {
  const [start, end] = [node.range?.[0] ?? 0, node.range?.[1] ?? 0];
  const json = node.toJSON() as Record<string, unknown>;
  return splice(source, start, end, blockText(json, column(source, start), true));
}

function keyColumn(node: YAMLMap, source: string): number {
  const first = node.items[0] as Pair<YamlNode, YamlNode> | undefined;
  return first?.key?.range ? column(source, first.key.range[0]) : 2;
}

/** Sets option {@code key} to {@code text} (already in YAML form), or removes it when undefined. */
function setPair(node: YAMLMap, source: string, key: string, text: string | undefined): string {
  if (node.flow) {
    if (text === undefined) node.delete(key);
    else node.set(key, parseDocument(text).contents);
    const inline = node.clone();
    inline.comment = undefined;
    inline.commentBefore = undefined;
    const replacement = new Document(inline).toString(FLOW_OUT).trimEnd();
    return splice(source, node.range?.[0] ?? 0, node.range?.[1] ?? 0, replacement);
  }
  const pair = pairOf(node, key);
  if (pair) {
    const keyStart = pair.key.range?.[0] ?? 0;
    const end = pair.value ? contentEnd(pair.value) : (pair.key.range?.[1] ?? keyStart);
    if (text === undefined) return removeLines(source, keyStart, end);
    const colon = source.indexOf(":", pair.key.range?.[1] ?? keyStart);
    return splice(source, colon + 1, end, " " + text);
  }
  if (text === undefined) return source;
  return insertLines(source, contentEnd(node), " ".repeat(keyColumn(node, source)) + key + ": " + text);
}

/** Sets a node option: a scalar, a list (written in flow style) or nothing to remove it. */
export function setOption(
  source: string,
  nodeId: string,
  key: OptionKey,
  value: string | string[] | undefined,
): string {
  return edit(source, nodeId, (node, text) => writeOption(node, text, key, value));
}

function writeOption(node: YAMLMap, text: string, key: string, value: unknown): string {
  if (Array.isArray(value)) {
    return setPair(node, text, key, value.length === 0 ? undefined : listText(value.map(String)));
  }
  return setPair(node, text, key, value === undefined ? undefined : flowText(value));
}

/**
 * Sets any option of a node, keeping the rest of the text as written: a number, boolean or string
 * as a scalar of that type, a list in flow style, `undefined` (or an empty list) to remove the key.
 * The text is returned unchanged when it does not parse or has no such node.
 */
export function setNodeOption(source: string, nodeId: string, key: string, value: unknown): string {
  return edit(source, nodeId, (node, text) => writeOption(node, text, key, value), ALL_NODES);
}

/** The values a node gives `keys`, as parsed; keys it does not set are left out. */
export function readNodeOptions(source: string, nodeId: string, keys: string[]): Record<string, unknown> {
  const document = parseDocument(source, PARSE);
  const node = document.errors.length > 0 ? undefined : findNode(document, nodeId, ALL_NODES);
  if (!node) return {};
  const values: Record<string, unknown> = {};
  for (const key of keys) {
    const pair = pairOf(node, key);
    if (pair?.value) values[key] = (pair.value as { toJSON(): unknown }).toJSON();
  }
  return values;
}

/** Adds an entry at the end of {@code mapping}, creating the list when there is none. */
export function addEntry(source: string, nodeId: string, entry: MappingEntry): string {
  return edit(source, nodeId, (node, text) => {
    const pair = pairOf(node, "mapping");
    const list = pair?.value;
    if (isSeq(list) && !list.flow && list.items.length > 0) {
      const last = list.items[list.items.length - 1] as YamlNode;
      const start = last.range?.[0] ?? 0;
      const dash = text.slice(lineStart(text, start), start).replace(/-\s*$/, "");
      return insertLines(text, contentEnd(last), dash + "- " + flowText(plain(entry)));
    }
    const entries = isSeq(list) ? list.items.map(entryOf) : [];
    return writeMapping(node, text, [...entries, entry]);
  });
}

/** Writes the whole mapping list in block style with one flow entry per line. */
function writeMapping(node: YAMLMap, source: string, entries: MappingEntry[]): string {
  if (entries.length === 0) return setPair(node, source, "mapping", undefined);
  const indent = " ".repeat(keyColumn(node, source) + 2);
  const lines = entries.map((e) => indent + "- " + flowText(plain(e))).join("\n");
  const pair = pairOf(node, "mapping");
  if (pair) {
    const keyStart = pair.key.range?.[0] ?? 0;
    const end = pair.value ? contentEnd(pair.value) : (pair.key.range?.[1] ?? keyStart);
    const colon = source.indexOf(":", pair.key.range?.[1] ?? keyStart);
    return splice(source, colon + 1, end, "\n" + lines);
  }
  return insertLines(source, contentEnd(node), " ".repeat(keyColumn(node, source)) + "mapping:\n" + lines);
}

/** Replaces entry {@code index}, keeping the style it was written in and the comments around it. */
export function setEntry(source: string, nodeId: string, index: number, entry: MappingEntry): string {
  return edit(source, nodeId, (node, text) => {
    const list = pairOf(node, "mapping")?.value;
    if (!isSeq(list) || index < 0 || index >= list.items.length) return text;
    if (list.flow) {
      const entries = list.items.map(entryOf);
      entries[index] = entry;
      return writeMapping(node, text, entries);
    }
    const item = list.items[index] as YamlNode;
    const start = item.range?.[0] ?? 0;
    const end = contentEnd(item);
    const replacement =
      isMap(item) && !item.flow ? blockText(plain(entry), column(text, start)) : flowText(plain(entry));
    return splice(text, start, end, replacement);
  });
}

/** Removes entry {@code index}; removing the last one removes {@code mapping}. */
export function removeEntry(source: string, nodeId: string, index: number): string {
  return edit(source, nodeId, (node, text) => {
    const list = pairOf(node, "mapping")?.value;
    if (!isSeq(list) || index < 0 || index >= list.items.length) return text;
    if (list.items.length === 1) return setPair(node, text, "mapping", undefined);
    if (list.flow) {
      const entries = list.items.map(entryOf);
      entries.splice(index, 1);
      return writeMapping(node, text, entries);
    }
    const item = list.items[index] as YamlNode;
    return removeLines(text, item.range?.[0] ?? 0, contentEnd(item));
  });
}

/**
 * Writes {@code key} as a block list with one flow item per line, e.g. the rules of a field mapper;
 * an empty list removes the key. Comments inside the old list are not kept.
 */
function writeFlowList(node: YAMLMap, source: string, key: string, items: Record<string, unknown>[]): string {
  if (items.length === 0) return setPair(node, source, key, undefined);
  const indent = " ".repeat(keyColumn(node, source) + 2);
  return writeBlock(node, source, key, items.map((item) => indent + "- " + flowText(item)).join("\n"));
}

/** Writes {@code key} as a block map with one flow value per line; an empty map removes the key. */
function writeFlowMap(node: YAMLMap, source: string, key: string, entries: [string, unknown][]): string {
  if (entries.length === 0) return setPair(node, source, key, undefined);
  const indent = " ".repeat(keyColumn(node, source) + 2);
  return writeBlock(
    node,
    source,
    key,
    entries.map(([name, value]) => indent + flowText(name) + ": " + flowText(value)).join("\n"),
  );
}

function writeBlock(node: YAMLMap, source: string, key: string, lines: string): string {
  const pair = pairOf(node, key);
  if (pair) {
    const keyStart = pair.key.range?.[0] ?? 0;
    const end = pair.value ? contentEnd(pair.value) : (pair.key.range?.[1] ?? keyStart);
    const colon = source.indexOf(":", pair.key.range?.[1] ?? keyStart);
    return splice(source, colon + 1, end, "\n" + lines);
  }
  return insertLines(source, contentEnd(node), " ".repeat(keyColumn(node, source)) + key + ":\n" + lines);
}

function plainRule(rule: MappingRule): Record<string, string | boolean> {
  const out: Record<string, string | boolean> = {};
  for (const key of RULE_KEYS) {
    const value = rule[key];
    if (value === undefined || value.trim() === "") continue;
    out[key] = key === "drop" ? value === "true" : value;
  }
  return out;
}

/** Writes the rules of field mapper {@code nodeId}, one per line; none removes {@code rules}. */
export function setRules(source: string, nodeId: string, rules: MappingRule[]): string {
  return edit(source, nodeId, (node, text) => writeFlowList(node, text, "rules", rules.map(plainRule)));
}

/** Writes {@code add-columns}, one column per line; none removes it. */
export function setAddColumns(source: string, nodeId: string, columns: [string, string][]): string {
  return edit(source, nodeId, (node, text) =>
    writeFlowMap(
      node,
      text,
      "add-columns",
      columns.filter(([name]) => name.trim() !== ""),
    ),
  );
}

function plainSettings(settings: TableSettings): Record<string, unknown> {
  const out: Record<string, unknown> = {};
  if (settings.mapping && settings.mapping.length > 0) out.mapping = settings.mapping.map(plain);
  if (settings.drop && settings.drop.length > 0) out.drop = settings.drop;
  if (settings.others) out.others = settings.others;
  return out;
}

/**
 * Writes {@code per-table}, one table per line; a table without settings is left out, and none
 * removes the key. Comments inside the old block are not kept.
 */
export function setPerTable(source: string, nodeId: string, tables: Record<string, TableSettings>): string {
  return edit(source, nodeId, (node, text) =>
    writeFlowMap(
      node,
      text,
      "per-table",
      Object.entries(tables)
        .map(([name, settings]): [string, unknown] => [name, plainSettings(settings)])
        .filter(([, value]) => Object.keys(value as object).length > 0),
    ),
  );
}

/** Writes {@code key} of any node as a block list of flow maps, one per line; none removes it. */
export function setNodeList(source: string, nodeId: string, key: string, items: Record<string, unknown>[]): string {
  return edit(source, nodeId, (node, text) => writeFlowList(node, text, key, items), ALL_NODES);
}

/** Writes {@code key} of any node as a block map, one entry per line; none removes it. */
export function setNodeMap(source: string, nodeId: string, key: string, entries: [string, unknown][]): string {
  return edit(source, nodeId, (node, text) => writeFlowMap(node, text, key, entries), ALL_NODES);
}

/** Appends a node to its top-level section. Block sequences keep their original text and comments. */
export function appendNode(source: string, section: string, node: { id: string; type: string }): string {
  const document = parseDocument(source);
  const root = document.contents;
  if (document.errors.length > 0 || !isMap(root)) return source;
  const list = root.get(section, true);
  if (list != null && !isMap(list) && !isSeq(list)) return source;
  if (isSeq(list) && !list.flow && list.items.length > 0) {
    const start = list.range?.[0];
    if (start === undefined) return source;
    const indent = column(source, start);
    const entry = " ".repeat(indent) + "- " + blockText(node, indent + 2);
    return insertLines(source, contentEnd(list), entry);
  }
  if (list == null && !root.flow && !root.has(section)) {
    return insertLines(source, contentEnd(root), section + ":\n  - " + blockText(node, 4));
  }
  if (isSeq(list)) list.add(node);
  else document.set(section, list ? [list, node] : [node]);
  return document.toString();
}

// ------------------------------------------------------------------ env

/** The sections env settings are written before when the job has no env yet. */
const SECTIONS = ["source", "transform", "sink"];

/** Keys of env that hold maps of their own and are not flattened. */
const ENV_MAPS = new Set(["variables"]);

function flattenEnv(value: unknown, prefix: string, out: Record<string, unknown>) {
  if (value && typeof value === "object" && !Array.isArray(value)) {
    for (const [key, each] of Object.entries(value as Record<string, unknown>)) {
      const full = prefix ? `${prefix}.${key}` : key;
      if (!prefix && ENV_MAPS.has(key)) out[full] = each;
      else flattenEnv(each, full, out);
    }
  } else if (prefix) {
    out[prefix] = value;
  }
}

/**
 * The settings of the job's env by their full keys: `checkpoint.interval` whether it is written
 * flat or nested as `checkpoint: { interval: ... }`; empty when the text does not parse.
 */
export function readEnvOptions(source: string): Record<string, unknown> {
  const document = parseDocument(source, PARSE);
  if (document.errors.length > 0 || !isMap(document.contents)) return {};
  const env = document.contents.get("env", true);
  const out: Record<string, unknown> = {};
  if (isMap(env)) flattenEnv(env.toJSON(), "", out);
  return out;
}

/** The maps from env down to the one holding `key`, with the key there; undefined when not set. */
function locate(map: YAMLMap, key: string): Array<{ map: YAMLMap; key: string }> | undefined {
  if (pairOf(map, key)) return [{ map, key }];
  for (const pair of map.items as Pair<YamlNode, YamlNode>[]) {
    const name = scalar(pair.key);
    if (name && key.startsWith(name + ".") && isMap(pair.value)) {
      const rest = locate(pair.value, key.slice(name.length + 1));
      if (rest) return [{ map, key: name }, ...rest];
    }
  }
  return undefined;
}

/**
 * Sets a setting of the job's env, keeping the rest of the text as written: where the key is
 * already written (flat or nested) it is changed there, else it is added flat to env, which is
 * created before the first node section when the job has none. `undefined` (or an empty list)
 * removes it, and a nested map it leaves empty. The text is returned unchanged when it does not
 * parse.
 */
export function setEnvOption(source: string, key: string, value: unknown): string {
  const document = parseDocument(source, PARSE);
  const root = document.contents;
  if (document.errors.length > 0 || !isMap(root)) return source;
  const removing = value === undefined || (Array.isArray(value) && value.length === 0);
  const envPair = pairOf(root, "env");
  const env = envPair?.value;
  if (isMap(env)) {
    const path = locate(env, key);
    if (path) {
      // removing the only key of a nested map removes the map
      let at = path.length - 1;
      while (removing && at > 0 && (path[at] as { map: YAMLMap }).map.items.length === 1) at--;
      const target = path[at] as { map: YAMLMap; key: string };
      return writeOption(target.map, source, target.key, removing ? undefined : value);
    }
    if (removing) return source;
    if (env.items.length > 0 || env.flow) return writeOption(env, source, key, value);
  }
  if (removing) return source;
  const line = key + ": " + (Array.isArray(value) ? listText(value.map(String)) : flowText(value));
  if (envPair) {
    // env: with nothing after it
    const colon = source.indexOf(":", envPair.key.range?.[1] ?? 0);
    const end = env ? contentEnd(env) : colon + 1;
    return splice(source, colon + 1, end, "\n  " + line);
  }
  if (root.flow) return source;
  const section = (root.items as Pair<YamlNode, YamlNode>[]).find((pair) => SECTIONS.includes(scalar(pair.key) ?? ""));
  const start = section?.key.range?.[0];
  if (start === undefined) return insertLines(source, contentEnd(root), "env:\n  " + line);
  const at = lineStart(source, start);
  return source.slice(0, at) + "env:\n  " + line + "\n" + source.slice(at);
}
