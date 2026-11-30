/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import { existsSync, readFileSync } from "node:fs";
import { join } from "node:path";

export interface ErrorEntry {
  code: string;
  name: string;
  category: string;
  kind: "TRANSIENT" | "DATA" | "FATAL";
  deprecated: boolean;
  message: Record<string, string>;
  hint: Record<string, string>;
  source: string;
}

function read<T>(file: string, fallback: T): T {
  const path = join(process.cwd(), "generated", file);
  return existsSync(path) ? (JSON.parse(readFileSync(path, "utf8")) as T) : fallback;
}

/** The error registry, exported by `pnpm generate`. */
export function errorEntries(): ErrorEntry[] {
  return read<ErrorEntry[]>("errors.json", []);
}

export interface FunctionEntry {
  name: string;
  category: string;
  syntax: string | null;
  deterministic: boolean;
  signatures: string[];
  description: Record<string, string>;
  nulls: Record<string, string> | null;
  examples: { expression: string; result: string }[];
}

/** The built-in function catalog, exported by `pnpm generate`. */
export function functionEntries(): FunctionEntry[] {
  return read<FunctionEntry[]>("functions.json", []);
}

export interface ApiOperation {
  id: string;
  method: string;
  path: string;
  tag: string;
  summary: Record<string, string>;
  description: Record<string, string>;
  parameters: { name: string; in: string; required: boolean; type: string; description: string }[];
  requestBody: string | null;
  responses: { status: string; description: string; type: string | null }[];
}

export interface ApiSchema {
  name: string;
  fields: { name: string; type: string; required: boolean }[];
}

/** The REST API from the server's OpenAPI document, exported by `pnpm generate`. */
export function apiReference(): { operations: ApiOperation[]; schemas: ApiSchema[] } {
  return read("api.json", { operations: [], schemas: [] });
}

export interface CliOption {
  names: string[];
  label: string | null;
  default: string | null;
  repeatable: boolean;
  description: Record<string, string>;
}

export interface CliCommand {
  name: string;
  anchor: string;
  synopsis: string;
  description: Record<string, string>;
  arguments: { label: string; repeatable: boolean; required: boolean; description: Record<string, string> }[];
  options: CliOption[];
}

export interface CliReferenceData {
  name: string;
  description: Record<string, string>;
  globalOptions: CliOption[];
  commands: CliCommand[];
  exitCodes: { code: number; description: Record<string, string> }[];
}

/** The commands of the CLI, exported by `pnpm generate` from pipeforge-cli/cli.json. */
export function cliReference(): CliReferenceData {
  return read<CliReferenceData>("cli.json", {
    name: "pipeforge",
    description: {},
    globalOptions: [],
    commands: [],
    exitCodes: [],
  });
}

export interface SettingEntry {
  key: string;
  file: string;
  type: string;
  default: string | null;
  derived: Record<string, string> | null;
  required: boolean;
  env: string;
  description: Record<string, string>;
}

/** The settings of the cluster processes, exported by `pnpm generate` from pipeforge-dist/configuration.json. */
export function settingEntries(): SettingEntry[] {
  return read<SettingEntry[]>("configuration.json", []);
}

export interface MetricEntry {
  name: string;
  scope: "job" | "node" | "subtask" | "edge" | "table" | "worker";
  type: string;
  unit: string;
  description: Record<string, string>;
}

/** The metric catalog of the engine, exported by `pnpm generate`. */
export function metricEntries(): MetricEntry[] {
  return read<MetricEntry[]>("metrics.json", []);
}

export interface PluginOption {
  key: string;
  type: string;
  requirement: "required" | "optional" | "one-of" | "conditional";
  default: unknown;
  description: string;
  group: string | null;
  min: number | null;
  max: number | null;
  values: string[];
  sensitive: boolean;
  deprecatedKeys: string[];
  since: string | null;
}

export interface PluginComponent {
  type: string;
  identifier: string;
  factory: string;
  capabilities: string[];
  options?: PluginOption[];
  exclusive?: string[][];
  conditions?: { option: string; value: unknown; required: string[] }[];
  nativeNamespaces?: string[];
}

/** A row of a plugin's type mapping table: a native type read as a logical one, or written from one. */
export interface TypeMappingEntry {
  logical?: string;
  native?: string;
  note?: string | null;
  /** A native type the plugin cannot read as such: it reads its text. */
  unsupported?: boolean;
}

export interface PluginEntry {
  id: string;
  name: string;
  version: string;
  description: string;
  datasource?: { type: string; versions: string[] };
  components: PluginComponent[];
  module: string;
  source: string;
  typeMapping: { read?: TypeMappingEntry[]; write?: TypeMappingEntry[] } | null;
  changelog: { commit: string; date: string; subject: string }[];
}

/** Every plugin's documentation data, exported by `pnpm generate`. */
export function pluginEntries(): PluginEntry[] {
  return read<PluginEntry[]>("plugins.json", []);
}

export function pluginEntry(id: string): PluginEntry | undefined {
  return pluginEntries().find((plugin) => plugin.id === id);
}
