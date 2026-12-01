/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import type { RunMetrics } from "@pipeforge/client";

/** The run analysis as the server returns it (design 29, schema version 2; version 1 has no skew and no subtask or target). */
export interface RunAnalysis {
  schemaVersion: string;
  job: string;
  status: string;
  windowFromMs: number;
  windowToMs: number;
  rates: { node: string; rowsInPerSecond: number; rowsOutPerSecond: number }[];
  bottleneck: {
    kind: BottleneckKind;
    node: string | null;
    evidence: {
      metric: string;
      node: string | null;
      value: number;
      subtask?: number | null;
      target?: string | null;
    }[];
    advice: { code: string; text: string }[];
  };
}

export type BottleneckKind = "THROTTLE" | "SKEW" | "TARGET" | "NETWORK" | "SOURCE" | "NONE" | "UNKNOWN";

/** The advice codes the UI words itself; others are shown in the server's English. */
export const ADVICE_CODES = [
  "rate-limit",
  "sink-parallelism",
  "check-target",
  "network-buffers",
  "check-network",
  "source-parallelism",
  "check-source",
  "split-evenly",
  "spread-input",
] as const;

export type AdviceCode = (typeof ADVICE_CODES)[number];

export function isAdviceCode(code: string): code is AdviceCode {
  return (ADVICE_CODES as readonly string[]).includes(code);
}

/** A share (0 to 1) as a percentage, a factor as "× n", other evidence as a number. */
export function evidenceValue(metric: string, value: number): string {
  if (metric.endsWith("Share") || metric.endsWith("Ratio")) return `${Math.round(value * 100)}%`;
  const number = new Intl.NumberFormat("en-US", { maximumFractionDigits: 1 }).format(value);
  return metric.endsWith("Factor") ? `× ${number}` : number;
}

/** Read and write rates between consecutive samples, in rows per second. */
export function rates(samples: { at?: string; rowsRead?: number; rowsWritten?: number }[]) {
  const read: { x: number; y: number }[] = [];
  const write: { x: number; y: number }[] = [];
  for (let i = 1; i < samples.length; i++) {
    const before = samples[i - 1];
    const after = samples[i];
    if (!before?.at || !after?.at) continue;
    const seconds = (Date.parse(after.at) - Date.parse(before.at)) / 1000;
    if (seconds <= 0) continue;
    const x = Date.parse(after.at);
    read.push({ x, y: Math.max(0, ((after.rowsRead ?? 0) - (before.rowsRead ?? 0)) / seconds) });
    write.push({ x, y: Math.max(0, ((after.rowsWritten ?? 0) - (before.rowsWritten ?? 0)) / seconds) });
  }
  return { read, write };
}

/** The share of the run's time that tasks waited for something, from 0 to 1. */
export function waitShare(metrics: RunMetrics, waitedMs: number | undefined): number {
  const running = metrics.elapsedMs && metrics.parallelism ? metrics.elapsedMs * metrics.parallelism : 0;
  return running > 0 ? Math.min(1, (waitedMs ?? 0) / running) : 0;
}

/** The progress of a run as its metrics tell it. */
export interface Progress {
  /** From 0 to 1. */
  share: number;
  /** Rows read of rows expected, or splits read of splits assigned. */
  by: "rows" | "splits";
  done: number;
  total: number;
  /** Whether the total is the database's estimate. */
  estimated: boolean;
  /** The time left at the current read rate, in ms; null when it cannot be told. */
  etaMs: number | null;
}

/**
 * The progress of a run (parallel batch design, section 6): by rows when the sources said how many
 * they will read, else by splits; null when neither is known. An estimate may be below the rows
 * read, so a running run shows at most 99%.
 */
export function progressOf(metrics: RunMetrics | undefined, running: boolean): Progress | null {
  if (!metrics) return null;
  const expected = metrics.rowsExpected ?? -1;
  const source = metrics.rowsExpectedSource;
  const read = metrics.rowsRead ?? 0;
  if (expected > 0 && (source === "PRECOUNT" || source === "STATISTICS" || source === "COMPLETED")) {
    const share = Math.min(read / expected, running ? 0.99 : 1);
    const rate = metrics.readRowsPerSecond ?? 0;
    const left = Math.max(0, expected - read);
    return {
      share,
      by: "rows",
      done: read,
      total: expected,
      estimated: source === "STATISTICS",
      etaMs: running && rate > 0 && left > 0 ? Math.round((left / rate) * 1000) : null,
    };
  }
  const total = metrics.splitsTotal ?? 0;
  if (total <= 0) return null;
  const done = metrics.splitsFinished ?? 0;
  return { share: done / total, by: "splits", done, total, estimated: false, etaMs: null };
}
