/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import type { RunMetrics } from "@pipeforge/client";
import { progressOf } from "@/features/run-detail/analysis";

const metrics = (change: Partial<RunMetrics>): RunMetrics => ({
  rowsRead: 250,
  readRowsPerSecond: 50,
  splitsTotal: 10,
  splitsFinished: 4,
  ...change,
});

describe("the progress of a run", () => {
  it("goes by rows when the sources said how many, by splits else", () => {
    expect(progressOf(metrics({ rowsExpected: 1000, rowsExpectedSource: "PRECOUNT" }), true)).toEqual({
      share: 0.25,
      by: "rows",
      done: 250,
      total: 1000,
      estimated: false,
      etaMs: 15_000,
    });
    expect(progressOf(metrics({ rowsExpected: 1000, rowsExpectedSource: "STATISTICS" }), true)?.estimated).toBe(true);
    expect(progressOf(metrics({ rowsExpected: -1, rowsExpectedSource: "SPLITS" }), true)).toEqual({
      share: 0.4,
      by: "splits",
      done: 4,
      total: 10,
      estimated: false,
      etaMs: null,
    });
    expect(progressOf(metrics({ splitsTotal: 0 }), true)).toBeNull();
    expect(progressOf(undefined, true)).toBeNull();
  });

  it("keeps a running run below 100% when the estimate is low, and has no time left once it ended", () => {
    const low = metrics({ rowsRead: 1200, rowsExpected: 1000, rowsExpectedSource: "STATISTICS" });
    expect(progressOf(low, true)?.share).toBe(0.99);
    expect(progressOf(low, true)?.etaMs).toBeNull();
    expect(
      progressOf(metrics({ rowsRead: 1000, rowsExpected: 1000, rowsExpectedSource: "COMPLETED" }), false),
    ).toMatchObject({
      share: 1,
      etaMs: null,
    });
    expect(
      progressOf(metrics({ rowsExpected: 1000, rowsExpectedSource: "PRECOUNT", readRowsPerSecond: 0 }), true)?.etaMs,
    ).toBeNull();
  });
});
