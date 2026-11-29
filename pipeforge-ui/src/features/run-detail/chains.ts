/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import type { components, RunMetrics } from "@pipeforge/client";
import type { StructureNode } from "@/features/job-editor/structure";

export type SubtaskMetrics = components["schemas"]["SubtaskMetrics"];
export type EdgeMetrics = components["schemas"]["EdgeMetrics"];

/** The run analysis calls a task skewed above this many times the median of its chain. */
export const SKEW_FACTOR = 2;
/** ... and with at least this many rows more than the median. */
export const SKEW_ROWS = 1000;

/** The chains of a run, named by their first node, as its metrics report them. */
export function chainIds(metrics: RunMetrics | undefined): Set<string> {
  const ids = new Set<string>();
  for (const task of metrics?.subtasks ?? []) if (task.vertex) ids.add(task.vertex);
  for (const edge of metrics?.edges ?? []) {
    if (edge.source) ids.add(edge.source);
    if (edge.target) ids.add(edge.target);
  }
  return ids;
}

/**
 * The chain a node runs in: the node itself when it starts one, else the chain of its only input.
 * Undefined when the metrics do not tell.
 */
export function chainOf(structure: StructureNode[], chains: Set<string>, id: string): string | undefined {
  const byId = new Map(structure.map((n) => [n.id, n]));
  const seen = new Set<string>();
  let current = byId.get(id);
  while (current && !seen.has(current.id)) {
    if (chains.has(current.id)) return current.id;
    seen.add(current.id);
    if (current.inputs.length !== 1) return undefined;
    current = byId.get(current.inputs[0]!);
  }
  return undefined;
}

/**
 * What the link from node `from` to node `to` is at run time: an exchange between two chains with
 * its metrics, a link inside one chain, or unknown before the run reports its chains.
 */
export function linkOf(
  structure: StructureNode[],
  metrics: RunMetrics | undefined,
  from: string,
  to: string,
): { kind: "exchange"; edge: EdgeMetrics | undefined; source: string } | { kind: "chained" } | { kind: "unknown" } {
  const chains = chainIds(metrics);
  if (chains.size === 0) return { kind: "unknown" };
  const source = chainOf(structure, chains, from);
  if (!chains.has(to))
    return source && source === chainOf(structure, chains, to) ? { kind: "chained" } : { kind: "unknown" };
  if (!source) return { kind: "unknown" };
  const edge = (metrics?.edges ?? []).find((e) => e.source === source && e.target === to);
  return { kind: "exchange", edge, source };
}

/** The tasks of a chain, by subtask. */
export function tasksOf(metrics: RunMetrics | undefined, chain: string): SubtaskMetrics[] {
  return (metrics?.subtasks ?? [])
    .filter((t) => t.vertex === chain)
    .sort((a, b) => (a.subtask ?? 0) - (b.subtask ?? 0));
}

export function median(values: number[]): number {
  const sorted = [...values].sort((a, b) => a - b);
  const n = sorted.length;
  if (n === 0) return 0;
  return n % 2 === 1 ? sorted[(n - 1) / 2]! : (sorted[n / 2 - 1]! + sorted[n / 2]!) / 2;
}

/** The tasks of a chain that took far more rows than the others, by the rule of the run analysis. */
export function skewedTasks(tasks: SubtaskMetrics[]): Set<number> {
  const skewed = new Set<number>();
  if (tasks.length < 2) return skewed;
  const middle = median(tasks.map((t) => t.rowsIn ?? 0));
  for (const task of tasks) {
    const rows = task.rowsIn ?? 0;
    if (rows > SKEW_FACTOR * middle && rows - middle >= SKEW_ROWS) skewed.add(task.subtask ?? 0);
  }
  return skewed;
}

/** The time a task was busy: running, not idle and not waiting for network buffers. */
export function busyMs(task: SubtaskMetrics): number {
  return Math.max(0, (task.runningMs ?? 0) - (task.idleMs ?? 0) - (task.backpressuredMs ?? 0));
}

/** The share of their running time the tasks waited for network buffers, 0 to 1; undefined before they ran. */
export function backpressureShare(tasks: SubtaskMetrics[]): number | undefined {
  const running = tasks.reduce((sum, t) => sum + (t.runningMs ?? 0), 0);
  if (running <= 0) return undefined;
  return Math.min(1, tasks.reduce((sum, t) => sum + (t.backpressuredMs ?? 0), 0) / running);
}
