/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import type { Page } from "@playwright/test";
import { deriveRows, findColumn } from "../src/features/field-mapping/model";
import { readMapper, type MappingRule } from "../src/features/field-mapping/yamlEdit";
import { JOB_SCHEMA } from "../test/features/job-editor/schema-fixture";
// The function and error code catalogs as the server answers them, in both languages.
import ERRORS_EN from "./fixtures/errors.en-US.json" with { type: "json" };
import ERRORS_ZH from "./fixtures/errors.zh-CN.json" with { type: "json" };
import FUNCTIONS_EN from "./fixtures/functions.en-US.json" with { type: "json" };
import FUNCTIONS_ZH from "./fixtures/functions.zh-CN.json" with { type: "json" };

const chinese = (language: string) => language.startsWith("zh");

/** The plan of the example job, as POST /api/v1/explain answers it. */
export const PLAN = {
  plan: {
    job: {
      name: "orders-daily",
      engine: "native",
      mode: "batch",
      modeDerived: true,
      delivery: "at-least-once",
      parallelism: 2,
      timezone: "UTC",
    },
    variables: { biz_date: "2026-11-10" },
    nodes: [
      {
        id: "orders",
        kind: "source",
        type: "fake",
        plugin: "fake@0.1.0",
        inputs: [],
        inputsImplied: false,
        parallelism: 2,
        boundedness: "bounded",
        options: [{ key: "rows", value: 100, origin: "node", sensitive: false }],
        inputTables: [],
        outputTables: [
          {
            id: "demo.orders",
            columns: [
              { name: "id", type: "INT64", nullable: false },
              { name: "name", type: "STRING(20)", nullable: true },
              { name: "amount", type: "DECIMAL(10, 2)", nullable: true },
            ],
            primaryKey: ["id"],
            partitionKeys: [],
          },
        ],
      },
      {
        id: "rename",
        kind: "transform",
        type: "field-mapper",
        plugin: "field-mapper@0.1.0",
        inputs: ["orders"],
        inputsImplied: true,
        parallelism: 2,
        options: [],
        inputTables: [],
        outputTables: [],
      },
      {
        id: "print",
        kind: "sink",
        type: "console",
        plugin: "console@0.1.0",
        inputs: ["rename"],
        inputsImplied: true,
        parallelism: 2,
        options: [{ key: "limit", value: 50, origin: "cluster", sensitive: false }],
        inputTables: [],
        outputTables: [],
      },
    ],
    warnings: [],
  },
  text: "Job orders-daily  mode=batch (derived)  delivery=at-least-once  engine=native  parallelism=2  timezone=UTC\n",
};

/**
 * The plan of a job: the example plan, with the output of the field mapper rename derived from
 * its options in the definition the way the plugin derives it (names, order, types of entries).
 */
/** What a PostgreSQL sink that creates dw.orders says about the columns of the example job. */
const POSTGRES_MAPPING = {
  sink: "print",
  input: "demo.orders",
  target: "dw.orders",
  exists: false,
  saveMode: "CREATE_IF_NOT_EXISTS / APPEND",
  columns: [
    {
      column: "id",
      source: "orders.demo.orders.id",
      sourceType: "INT64 NOT NULL",
      type: "INT64 NOT NULL",
      conversions: [],
      target: "id",
      targetType: "bigint",
      rule: "mapping table",
    },
    {
      column: "name",
      source: "orders.demo.orders.name",
      sourceType: "STRING(20)",
      type: "STRING(20)",
      conversions: [],
      target: "name",
      targetType: "varchar(10)",
      rule: "type-hints.columns: dw.orders.name",
    },
    {
      column: "amount",
      source: "orders.demo.orders.amount",
      sourceType: "DECIMAL(10, 2)",
      type: "DECIMAL(10, 2)",
      conversions: [],
      target: "amount",
      targetType: "numeric(10, 2)",
      rule: "mapping table",
    },
  ],
  statements: [
    'CREATE TABLE "dw"."orders" (\n  "id" bigint NOT NULL,\n  "name" varchar(10),\n  "amount" numeric(10, 2),\n  PRIMARY KEY ("id")\n)',
  ],
  warnings: ["column 'name' (STRING(20)) written as STRING(10): values longer than 10 are truncated"],
};

/** The column mappings of a plan, as the server adds them: the sink's when it is PostgreSQL, else none. */
function mappings(definition: string, plan: typeof PLAN) {
  if (definition.includes("jdbc-postgres")) return [POSTGRES_MAPPING];
  const print = plan.plan.nodes.find((n) => n.kind === "sink");
  const input = (print?.inputTables as { id: string; columns: { name: string; type: string }[] }[] | undefined)?.[0];
  if (!print || !input) return [];
  return [
    {
      sink: print.id,
      input: input.id,
      columns: input.columns.map((c) => ({ column: c.name, type: c.type, conversions: [] })),
      statements: [],
      warnings: [],
    },
  ];
}

function explain(body: string) {
  const definition = (JSON.parse(body) as { definition: string }).definition;
  if (definition.includes("warehouse")) return runPlan();
  const planned = explainPlan(definition);
  return { ...planned, mappings: mappings(definition, planned) };
}

/**
 * A kept column as the rules of the plugin make it, for the mocks: the first rule whose
 * match-table and match-column match the whole names renames it (with ${1}) or drops it.
 */
function ruled(
  rules: MappingRule[],
  table: string,
  input: string,
  column: { name: string; type: string; nullable: boolean },
) {
  for (const [index, rule] of rules.entries()) {
    if (rule["match-table"] && !new RegExp(`^(?:${rule["match-table"]})$`).test(table)) continue;
    const match = rule["match-column"] ? new RegExp(`^(?:${rule["match-column"]})$`).exec(input) : null;
    if (rule["match-column"] && !match) continue;
    if (!rule["match-column"] && !rule["match-table"]) continue;
    const label = `rules[${index + 1}]: ${["match-table", "match-column"]
      .filter((key) => rule[key as keyof MappingRule])
      .map((key) => `${key} ${rule[key as keyof MappingRule]}`)
      .join(", ")} -> ${rule.drop === "true" ? "drop" : `to ${rule.to ?? ""}`}`;
    if (rule.drop === "true") return [];
    const name = (rule.to ?? column.name).replace(/\$\{(\d)\}/g, (_, n: string) => match?.[Number(n)] ?? "");
    return [{ ...column, name, mappedFrom: input, mappedBy: label }];
  }
  return [column];
}

function explainPlan(definition: string) {
  const plan = structuredClone(PLAN);
  const [orders, rename, print] = plan.plan.nodes;
  const input = orders?.outputTables[0];
  const options = readMapper(definition, "rename");
  if (!input || !rename || !print || !options) return plan;
  const columns = input.columns.map((c) => ({ name: c.name, type: c.type, nullable: c.nullable }));
  const output = {
    ...input,
    primaryKey: [],
    columns: [
      ...deriveRows(options, columns).flatMap((row) => {
        const column = {
          name: row.name,
          type:
            row.type ??
            (row.source === "column" && row.input ? (findColumn(columns, row.input)?.type ?? "STRING") : "STRING"),
          nullable: true,
        };
        return row.entry === null && row.input ? ruled(options.rules, input.id, row.input, column) : [column];
      }),
      ...options.addColumns.map(([name]) => ({ name, type: "STRING", nullable: false, mappedBy: "add-columns" })),
    ],
  };
  (rename as { inputTables: unknown[] }).inputTables = [input];
  (rename as { outputTables: unknown[] }).outputTables = [output];
  (print as { inputTables: unknown[] }).inputTables = [output];
  return plan;
}

/** Validation like the server's: a kafka sink fails at the node print, in the requested language. */
function validate(body: string, language: string) {
  return body.includes("kafka")
    ? {
        valid: false,
        errors: [
          {
            code: "PF-PLUG-0001",
            message: chinese(language) ? "sink 插件 'kafka' 未安装" : "The sink plugin 'kafka' is not installed",
            hint: chinese(language)
              ? "把插件安装到 plugins 目录，或者检查插件名称的拼写。"
              : "Install the plugin into the plugins directory, or check the spelling of its name.",
            scope: { node: "print" },
          },
        ],
        warnings: [],
      }
    : { valid: true, errors: [], warnings: [] };
}

const FAKE_SOURCE = {
  type: "source",
  identifier: "fake",
  plugin: "fake@0.1.0",
  options: [
    {
      key: "table",
      type: "string",
      requirement: "required",
      description: "Name of the table to generate, e.g. demo.orders.",
    },
    {
      key: "schema",
      type: "list",
      requirement: "required",
      description: "Columns of the table: name, type and generator.",
    },
    {
      key: "rows",
      type: "long",
      requirement: "one-of",
      defaultValue: 1000,
      min: 0,
      description: "Rows to generate; the source is bounded.",
    },
    {
      key: "rate",
      type: "int",
      requirement: "one-of",
      min: 1,
      description: "Rows per second; the source never ends.",
    },
    {
      key: "disorder",
      type: "enum",
      requirement: "optional",
      defaultValue: "none",
      values: ["none", "shuffle", "late"],
      description: "Emit rows out of order to test event-time handling.",
    },
    {
      key: "seed",
      type: "long",
      requirement: "conditional",
      description: "Seed of the random generator.",
      since: "0.1.0",
    },
  ],
  exclusive: [["rows", "rate"]],
  conditions: [{ option: "disorder", value: "shuffle", required: ["seed"] }],
  nativeNamespaces: [],
};

const CONSOLE_SINK = {
  type: "sink",
  identifier: "console",
  plugin: "console@0.1.0",
  options: [
    {
      key: "format",
      type: "enum",
      requirement: "optional",
      defaultValue: "table",
      values: ["table", "json"],
      description: "How rows are printed.",
    },
    {
      key: "limit",
      type: "long",
      requirement: "optional",
      defaultValue: 100,
      min: 0,
      description: "Rows to print; 0 prints all.",
    },
  ],
  exclusive: [],
  conditions: [],
  nativeNamespaces: [],
};

/** Evaluates like the server: the example expression, NULL for a missing value, an error for a typo. */
function evaluate(body: string, language: string) {
  const request = JSON.parse(body) as { expression: string };
  if (request.expression.includes("UPPR")) {
    return {
      status: 400,
      code: "PF-PLAN-0007",
      params: { line: 1, column: 1, reason: "unknown function UPPR" },
      message: chinese(language)
        ? "表达式 'UPPR(name)' 在第 1 行第 1 列有误：unknown function UPPR"
        : "The expression 'UPPR(name)' is invalid at line 1, column 1: unknown function UPPR",
      hint: chinese(language)
        ? "检查语法、列名以及函数的参数类型。"
        : "Check the syntax, the column names and the argument types of the functions.",
    };
  }
  return { type: "STRING", value: "PIPEFORGE pays 25.00", deterministic: true };
}

/** API answers of a server with two plugins, one rejected package, functions, error codes and jobs. */
/** Runs of the cluster, the running one started 95 seconds ago so that its duration reads well. */
export function runs() {
  const ago = (seconds: number) => new Date(Date.now() - seconds * 1000).toISOString();
  return {
    runs: [
      {
        id: "3d0f9c1a-5b7e-4c2a-9f10-6a8e2b4c7d01",
        job: "orders-daily",
        status: "RUNNING",
        submittedAt: ago(97),
        startedAt: ago(95),
        updatedAt: ago(2),
        rowsRead: 4_812_000,
        rowsWritten: 4_790_500,
      },
      {
        id: "a71c2e44-8d1f-4b6a-b2c9-0e5f3a9d8c12",
        job: "users-sync",
        status: "FAILED",
        submittedAt: ago(3_720),
        startedAt: ago(3_718),
        endedAt: ago(3_655),
        updatedAt: ago(3_655),
        rowsRead: 120_000,
        rowsWritten: 118_200,
        error: { code: "PF-DATA-0009", message: "'out' refused a row: Data too long for column 'name'" },
      },
      {
        id: "5e2b8f90-1c3d-4e7a-8b6f-2d9c0a1e4f23",
        job: "orders-daily",
        status: "SUCCESS",
        submittedAt: ago(86_500),
        startedAt: ago(86_498),
        endedAt: ago(85_102),
        updatedAt: ago(85_102),
        rowsRead: 52_340_118,
        rowsWritten: 52_340_118,
      },
      {
        id: "c9a4d7e2-6f0b-4a1c-9e3d-7b2f5c8a0e34",
        job: "inventory-snapshot",
        status: "CANCELLED",
        submittedAt: ago(172_900),
        startedAt: ago(172_898),
        endedAt: ago(172_100),
        updatedAt: ago(172_100),
        rowsRead: 3_100_000,
        rowsWritten: 3_099_000,
      },
    ],
  };
}

/** The plan of the run's definition: what the run page reads the partitioning of its edges from. */
function runPlan() {
  return {
    plan: {
      ...PLAN.plan,
      nodes: [],
      edges: [
        { from: "orders", to: "enrich", partition: "forward", specified: false },
        { from: "enrich", to: "warehouse", partition: "hash(order_id)", specified: true },
      ],
    },
    text: "",
  };
}

/** The failed run of {@link runs}: its sink rolls back, and its rollback failed. */
export const FAILED_RUN_ID = "a71c2e44-8d1f-4b6a-b2c9-0e5f3a9d8c12";

function failedRunDetail() {
  return {
    run: runs().runs[1],
    definition: [
      "version: 1",
      "name: users-sync",
      "source:",
      "  - id: users",
      "    type: mysql",
      "sink:",
      "  - id: out",
      "    type: jdbc-postgres",
      "    table: crm.users",
      "    on-failure: rollback",
      "    rollback.strategy: staging-swap",
      "",
    ].join("\n"),
    transitions: [],
  };
}

/** The one attempt of the failed run: rolled back after it failed, which failed, then by hand. */
function failedRunAttempts() {
  const ago = (seconds: number) => new Date(Date.now() - seconds * 1000).toISOString();
  return [
    {
      attempt: 1,
      status: "FAILED",
      startedAt: ago(3_718),
      endedAt: ago(3_655),
      elapsedMs: 61_000,
      rowsRead: 120_000,
      rowsWritten: 118_200,
      rowsDirty: 0,
      error: { code: "PF-DATA-0009", message: "'out' refused a row: Data too long for column 'name'" },
      rollbackDurationMs: 47_000,
      rollbacks: [
        {
          startedAt: ago(3_700),
          endedAt: ago(3_658),
          result: "FAILED",
          byHand: false,
          error: "PF-SINK-0004 The rollback of out failed: connection to crm-db.internal:5432 refused",
        },
        { startedAt: ago(3_660), endedAt: ago(3_655), result: "SUCCEEDED", byHand: true },
      ],
    },
  ];
}

/** The running run of {@link runs}, with its metrics, analysis and two minutes of samples. */
export const RUN_ID = "3d0f9c1a-5b7e-4c2a-9f10-6a8e2b4c7d01";

function runDetail() {
  return {
    run: runs().runs[0],
    definition: [
      "version: 1",
      "name: orders-daily",
      "env:",
      "  parallelism: 4",
      "source:",
      "  - id: orders",
      "    type: mysql",
      "transform:",
      "  - id: enrich",
      "    type: field-mapper",
      "sink:",
      "  - id: warehouse",
      "    type: postgresql",
      "    parallelism: 2",
      '    inputs: [{ from: enrich, partition: "hash(order_id)" }]',
      "",
    ].join("\n"),
    transitions: [],
  };
}

function runMetrics() {
  return {
    elapsedMs: 95_000,
    parallelism: 4,
    rowsRead: 4_812_000,
    rowsExpected: 12_400_000,
    rowsExpectedSource: "STATISTICS",
    rowsWritten: 4_790_500,
    rowsInFlight: 21_500,
    rowsDirty: 12,
    readRowsPerSecond: 50_650,
    writeRowsPerSecond: 50_420,
    readerWaitMs: 239_400,
    writerWaitMs: 11_400,
    throttleWaitMs: 0,
    backpressuredMs: 3_800,
    splitsTotal: 16,
    splitsFinished: 9,
    nodes: [
      {
        node: "orders",
        rowsIn: 0,
        rowsOut: 4_812_000,
        rowsFiltered: 0,
        rowsExpanded: 0,
        rowsDirty: 0,
        bytesIn: 0,
        bytesOut: 1_203_000_000,
      },
      {
        node: "enrich",
        rowsIn: 4_812_000,
        rowsOut: 4_790_500,
        rowsFiltered: 21_488,
        rowsExpanded: 0,
        rowsDirty: 12,
        bytesIn: 1_203_000_000,
        bytesOut: 1_149_720_000,
      },
      {
        node: "warehouse",
        rowsIn: 4_790_500,
        rowsOut: 4_790_500,
        rowsFiltered: 0,
        rowsExpanded: 0,
        rowsDirty: 0,
        bytesIn: 1_149_720_000,
        bytesOut: 0,
        counters: { charsetReplacements: 37 },
      },
    ],
    // orders and enrich run in one chain of four tasks; the sink in a chain of two
    subtasks: [
      ...[1_310_000, 1_150_000, 1_202_000, 1_150_000].map((rows, subtask) => ({
        vertex: "orders",
        subtask,
        worker: `worker-${(subtask % 3) + 1}`,
        rowsIn: rows,
        rowsOut: rows,
        runningMs: 95_000,
        idleMs: 3_000,
        backpressuredMs: [21_000, 17_500, 19_000, 18_000][subtask]!,
      })),
      ...[2_402_000, 2_388_500].map((rows, subtask) => ({
        vertex: "warehouse",
        subtask,
        worker: `worker-${subtask + 1}`,
        rowsIn: rows,
        rowsOut: rows,
        runningMs: 95_000,
        idleMs: 0,
        backpressuredMs: 0,
      })),
    ],
    edges: [
      {
        source: "orders",
        target: "warehouse",
        localBytes: 383_240_000,
        remoteBytes: 766_480_000,
        creditWaitMs: 4_200,
        queuedBuffers: 6,
      },
    ],
  };
}

function runAnalysis() {
  return {
    schemaVersion: "2",
    job: "orders-daily",
    status: "RUNNING",
    windowFromMs: 85_000,
    windowToMs: 95_000,
    rates: [
      { node: "orders", rowsInPerSecond: 0, rowsOutPerSecond: 50_650 },
      { node: "enrich", rowsInPerSecond: 50_650, rowsOutPerSecond: 50_420 },
      { node: "warehouse", rowsInPerSecond: 50_420, rowsOutPerSecond: 50_420 },
    ],
    bottleneck: {
      kind: "TARGET",
      node: "warehouse",
      evidence: [
        { metric: "readerWaitShare", node: null, value: 0.63 },
        { metric: "writerWaitShare", node: null, value: 0.03 },
      ],
      advice: [
        { code: "sink-parallelism", text: "Raise the parallelism of warehouse" },
        { code: "check-target", text: "Check the write latency and the load of the target system" },
      ],
    },
  };
}

/** A sample every 10 seconds since the start; the rate climbs, then dips while the target is slow. */
function runHistory() {
  const now = Date.now();
  const rates = [0, 38_000, 52_000, 55_000, 54_000, 41_000, 36_000, 49_000, 53_000, 51_000];
  let read = 0;
  return rates.map((rate, i) => {
    read += rate * 10;
    return {
      at: new Date(now - (rates.length - 1 - i) * 10_000).toISOString(),
      elapsedMs: i * 10_000,
      rowsRead: read,
      // the writers fall behind while the target is slow and catch up afterwards
      rowsWritten: Math.max(0, read - [0, 9_000, 14_000, 16_000, 52_000, 120_000, 98_000, 40_000, 26_000, 21_500][i]!),
      rowsDirty: 0,
      rowsFailed: 0,
    };
  });
}

/**
 * Checkpoints every 12 seconds of the run that started 95 seconds ago, one that timed out under
 * backpressure, and a savepoint taken by hand.
 */
function runCheckpoints() {
  const started = Date.now() - 95_000;
  const at = (second: number, ms = 0) => new Date(started + second * 1000 + ms).toISOString();
  const tasks = (alignment: number) =>
    ["orders", "enrich", "warehouse"].flatMap((node, n) =>
      [0, 1, 2, 3].map((subtask) => ({
        task: `${RUN_ID}/${node}/${subtask}/0`,
        states: node === "enrich" ? 0 : 1,
        syncMs: 3 + n * 4 + subtask,
        asyncMs: 120 + n * 60 + subtask * 15,
        alignmentMs: node === "warehouse" ? alignment + subtask * 40 : 0,
        stateBytes: node === "orders" ? 6_400 + subtask * 120 : node === "warehouse" ? 2_150 : 0,
      })),
    );
  const checkpoint = (id: number, second: number, alignment: number) => ({
    id,
    attempt: 1,
    type: "CHECKPOINT",
    status: "COMPLETED",
    reason: "PERIODIC",
    triggeredAt: at(second),
    completedAt: at(second, 900 + alignment),
    sizeBytes: 34_800 + id * 210,
    path: `checkpoints/${RUN_ID}/chk-${id}/`,
    tasks: tasks(alignment),
  });
  return [
    checkpoint(7, 84, 260),
    {
      id: 6,
      attempt: 1,
      type: "CHECKPOINT",
      status: "FAILED",
      reason: "PERIODIC",
      triggeredAt: at(60),
      path: `checkpoints/${RUN_ID}/chk-6/`,
      error: { code: "PF-CKPT-0001", message: "Checkpoint 6 did not complete within 20 s: 4 task(s) did not answer" },
      tasks: [],
    },
    {
      id: 5,
      attempt: 1,
      type: "SAVEPOINT",
      status: "COMPLETED",
      reason: "SAVEPOINT",
      name: "before-index-rebuild",
      triggeredAt: at(52),
      completedAt: at(53, 200),
      sizeBytes: 35_600,
      path: `checkpoints/${RUN_ID}/sp-5/`,
      tasks: tasks(180),
    },
    checkpoint(4, 48, 140),
    checkpoint(3, 36, 90),
    checkpoint(2, 24, 60),
    checkpoint(1, 12, 40),
  ];
}

/** Two attempts of the running run: the first lost its source, the second goes on from checkpoint 4. */
function runAttempts() {
  const ago = (seconds: number) => new Date(Date.now() - seconds * 1000).toISOString();
  return [
    {
      attempt: 1,
      status: "FAILED",
      startedAt: ago(900),
      endedAt: ago(420),
      elapsedMs: 480_000,
      rowsRead: 2_940_000,
      rowsWritten: 2_918_400,
      rowsDirty: 7,
      error: {
        code: "PF-CONN-0003",
        message: "The connection to orders-db.internal:3306 was lost: Communications link failure",
      },
    },
    {
      attempt: 2,
      status: "RUNNING",
      startedAt: ago(95),
      restorePath: `checkpoints/${RUN_ID}/chk-4/`,
      elapsedMs: 95_000,
      rowsRead: 1_872_000,
      rowsWritten: 1_872_100,
      rowsDirty: 5,
    },
  ];
}

function runSplits() {
  const ranges = Array.from({ length: 16 }, (_, i) => i);
  return ranges
    .map((i) => ({
      node: "orders",
      split: `orders[id ${i * 250_000}..${(i + 1) * 250_000})`,
      subtask: i % 4,
      state: i < 9 ? "FINISHED" : i < 13 ? "ASSIGNED" : "PENDING",
    }))
    .filter((split) => split.state !== "PENDING");
}

function runTasks() {
  return ["orders", "enrich", "warehouse"].flatMap((vertex) =>
    [0, 1, 2, 3].map((subtask) => ({
      vertex,
      subtask,
      attempt: 0,
      state: "RUNNING",
      worker: `worker-${(subtask % 2) + 1}`,
    })),
  );
}

const TASK_LOG = [
  "2026-11-17 08:09:53.104 INFO  [orders-0] o.d.p.c.jdbc.JdbcSourceReader - reading orders[id 0..250000)",
  "2026-11-17 08:10:21.877 INFO  [orders-0] o.d.p.c.jdbc.JdbcSourceReader - finished orders[id 0..250000): 250000 rows in 28.8 s",
  "2026-11-17 08:10:21.879 INFO  [orders-0] o.d.p.c.jdbc.JdbcSourceReader - reading orders[id 1000000..1250000)",
  "2026-11-17 08:10:47.312 WARN  [orders-0] o.d.p.e.w.TaskExecutor - the write queue was full for 4.2 s; the sink is slower than the source",
  "2026-11-17 08:10:52.006 INFO  [orders-0] o.d.p.c.jdbc.JdbcSourceReader - finished orders[id 1000000..1250000): 250000 rows in 30.1 s",
  "2026-11-17 08:10:52.008 INFO  [orders-0] o.d.p.c.jdbc.JdbcSourceReader - reading orders[id 2000000..2250000)",
  "2026-11-17 08:11:03.551 ERROR [orders-0] o.d.p.c.jdbc.JdbcSourceReader - a read failed and is retried (1 of 3)",
  "java.sql.SQLTransientConnectionException: Communications link failure",
  "\tat com.mysql.cj.jdbc.exceptions.SQLError.createCommunicationsException(SQLError.java:175)",
  "2026-11-17 08:11:04.602 INFO  [orders-0] o.d.p.c.jdbc.JdbcSourceReader - reconnected; reading orders[id 2000000..2250000) from row 81200",
  "",
].join("\n");

/** The log of a task: the whole text on the first read, nothing new afterwards. */
function taskLog(url: URL) {
  const offset = Number(url.searchParams.get("offset") ?? "0");
  const contains = url.searchParams.get("contains") ?? "";
  const text =
    offset < 0
      ? TASK_LOG.split("\n")
          .filter((line) => line.includes(contains))
          .join("\n")
      : "";
  return { text: text && !text.endsWith("\n") ? `${text}\n` : text, offset: TASK_LOG.length, eof: false };
}

/** The rows of the example job: a dry run stops at 100 rows of demo.orders. */
function preview(body: string) {
  const request = JSON.parse(body) as { node?: string };
  const names = ["Ada", "Grace", "Linus", null, "Margaret", "Ken", "Barbara", "Dennis"];
  const rows = names.map((name, i) => [i + 1, name, i === 5 ? null : ((i * 37.5 + 12.25) % 400).toFixed(2)]);
  return {
    node: request.node ?? "print",
    outcome: "LIMIT",
    elapsedMs: 184,
    rowsRead: 100,
    tables: [
      {
        table: "demo.orders",
        columns: [
          { name: "id", type: "INT64" },
          { name: "name", type: "STRING(20)" },
          { name: "amount", type: "DECIMAL(10, 2)" },
        ],
        rows,
        truncated: true,
      },
    ],
  };
}

/** The drained workers of the mock cluster; drain and uncordon change it while a page is open. */
const drained = new Set(["worker-3"]);

/** Drain and uncordon of the mock workers, answered as the server does: no content. */
const DRAIN: Record<string, unknown> = Object.fromEntries(
  ["worker-1", "worker-2", "worker-3"].flatMap((id) => [
    [
      `/api/v1/cluster/workers/${id}/drain`,
      () => {
        drained.add(id);
        return { status: 200 };
      },
    ],
    [
      `/api/v1/cluster/workers/${id}/uncordon`,
      () => {
        drained.delete(id);
        return { status: 200 };
      },
    ],
  ]),
);

/** A cluster of three workers with eight slots each; the running run holds 12 of them. */
function cluster() {
  const GiB = 1024 ** 3;
  const worker = (n: number, held: string[], labels: Record<string, string>, heartbeat: number) => ({
    id: `worker-${n}`,
    rpcAddress: `10.0.4.${10 + n}:6124`,
    dataAddress: `10.0.4.${10 + n}:6125`,
    resourceGroup: n === 3 ? "reporting" : "default",
    labels,
    cpuCores: 16,
    taskHeapBytes: 8 * GiB,
    managedBytes: 4 * GiB,
    networkBytes: 512 * 1024 ** 2,
    tasksRunning: held.length,
    sinceHeartbeatMs: heartbeat,
    version: "0.1.0",
    health: health[`worker-${n}`] ?? null,
    draining: drained.has(`worker-${n}`),
    slots: Array.from({ length: 8 }, (_, index) => ({
      index,
      allocated: index < held.length,
      ...(index < held.length ? { job: held[index] } : {}),
    })),
  });
  const orders = (count: number) => Array.from({ length: count }, () => "orders-daily");
  const quota = 10 * GiB;
  const guard = (pausedRun: string | null, pauses: number, failures: number) => ({
    enabled: true,
    pausePercent: 85,
    failPercent: 92,
    pausedRun,
    pauses,
    failures,
  });
  const disk = (run: string, used: number) => ({
    run,
    usedBytes: used,
    quotaPercent: Math.round((used / quota) * 100),
  });
  const ORDERS = "3d0f9c1a-5b7e-4c2a-9f10-6a8e2b4c7d01";
  const USERS = "a71c2e44-8d1f-4b6a-b2c9-0e5f3a9d8c12";
  const health = {
    "worker-1": {
      heapUsedBytes: 5.1 * GiB,
      heapMaxBytes: 8 * GiB,
      heapPercent: 63,
      heapGuard: guard(null, 0, 0),
      leakedClassLoaders: 0,
      recentLeaks: [],
      diskQuotaBytes: quota,
      runs: [disk(ORDERS, 3.4 * GiB), disk(USERS, 0.2 * GiB)],
    },
    "worker-2": {
      heapUsedBytes: 7.1 * GiB,
      heapMaxBytes: 8 * GiB,
      heapPercent: 88,
      heapGuard: guard(ORDERS, 3, 0),
      leakedClassLoaders: 1,
      recentLeaks: [
        {
          plugin: "jdbc@0.1.0",
          run: "5e2b8f90-1c3d-4e7a-8b6f-2d9c0a1e4f23",
          holders: ["thread mysql-cj-abandoned-connection-cleanup (its context class loader)"],
        },
      ],
      diskQuotaBytes: quota,
      runs: [disk(ORDERS, 8.6 * GiB)],
    },
  } as Record<string, unknown>;
  return {
    master: { address: "10.0.4.10:6123", version: "0.1.0", protocol: "1.0", startedAt: "2026-11-17T06:00:00Z" },
    masters: [
      { address: "10.0.4.10:6123", role: "LEADER" },
      { address: "10.0.4.20:6123", role: "STANDBY" },
      { address: "10.0.4.30:6123", role: "UNREACHABLE", problem: "UNAVAILABLE: io exception" },
    ],
    leadership: {
      address: "10.0.4.10:6123",
      epoch: 3,
      acquiredAt: "2026-11-24T02:14:09Z",
      renewedAt: new Date(Date.now() - 2_000).toISOString(),
      released: false,
    },
    slots: 24,
    slotsUsed: 14,
    usage: 14 / 24,
    workers: [
      worker(1, [...orders(6), "users-sync"], { zone: "cn-north-1a", disk: "ssd" }, 1_400),
      worker(2, orders(6), { zone: "cn-north-1b", disk: "ssd" }, 3_100),
      worker(3, ["inventory-snapshot"], { zone: "cn-north-1a" }, 18_600),
    ],
  };
}

/** The tables of the running run: a whole shop database, one table skipped, one with errors. */
function runTables() {
  const table = (node: string, name: string, state: string, rows: number, rate: number, extra = {}) => ({
    node,
    table: name,
    state,
    rows,
    rowsPerSecond: rate,
    failedBatches: 0,
    ...extra,
  });
  return {
    truncated: false,
    tables: [
      table("orders", "shop.orders", "RUNNING", 1_284_310, 9_820),
      table("orders", "shop.order_items", "RUNNING", 3_902_115, 21_460),
      table("orders", "shop.customers", "FINISHED", 182_004, 0),
      table("orders", "shop.coupons", "WAITING", 0, 0),
      table("orders", "shop.audit_log", "SKIPPED", 0, 0, {
        errorMessage: "SELECT command denied to user 'sync'@'%' for table 'audit_log'",
      }),
      table("warehouse", "shop.orders", "RUNNING", 1_281_900, 9_790, {
        failedBatches: 2,
        errorCode: "PF-DATA-0009",
        errorMessage: "'warehouse' refused a row: Data too long for column 'note'",
      }),
      table("warehouse", "shop.order_items", "RUNNING", 3_899_000, 21_380),
      table("warehouse", "shop.customers", "FINISHED", 182_004, 0),
      table("warehouse", "shop.coupons", "WAITING", 0, 0),
    ],
  };
}

/** The schemas the running run registered for its orders table. */
function runSchemas() {
  const columns = [
    { name: "id", type: "INT64", nullable: false, comment: "order id" },
    { name: "customer_id", type: "INT64", nullable: false },
    { name: "amount", type: "DECIMAL(12, 2)", nullable: true, comment: "in yuan" },
    { name: "note", type: "STRING(200)", nullable: true },
    { name: "created_at", type: "TIMESTAMP(3)", nullable: false },
  ];
  return [
    {
      node: "orders",
      side: "SOURCE",
      table: "shop.orders",
      version: 4,
      fingerprint: "5d2f8e41c09a7b36e1f4",
      registeredAt: "2026-11-28T02:00:00Z",
      registeredBy: "2b7c4e9a-1f3d-4a6b-8c2e-9d0f1a3b5c7e",
      columns,
      primaryKey: ["id"],
      partitionKeys: [],
    },
    {
      node: "warehouse",
      side: "SINK",
      table: "shop.orders",
      version: 2,
      fingerprint: "a81c3f06d47e92b5c0d8",
      registeredAt: "2026-11-21T02:00:00Z",
      registeredBy: "7e1a2c3d-4b5f-4e6a-9b8c-0d1e2f3a4b5c",
      columns,
      primaryKey: ["id"],
      partitionKeys: [],
    },
  ];
}

export const SERVER: Record<string, unknown> = {
  [`/api/v1/runs/${RUN_ID}/tables`]: () => runTables(),
  [`/api/v1/runs/${RUN_ID}/schemas`]: () => runSchemas(),
  "/api/v1/cluster": () => cluster(),
  ...DRAIN,
  [`/api/v1/runs/${RUN_ID}/splits`]: () => runSplits(),
  [`/api/v1/runs/${RUN_ID}/checkpoints`]: () => runCheckpoints(),
  [`/api/v1/runs/${RUN_ID}/attempts`]: () => runAttempts(),
  [`/api/v1/runs/${RUN_ID}/pause`]: () => ({ ...runs().runs[0], status: "PAUSING" }),
  [`/api/v1/runs/${RUN_ID}/tasks`]: () => runTasks(),
  [`/api/v1/runs/${RUN_ID}/logs`]: (_body: string, _language: string, url: URL) => taskLog(url),
  // a submitted run (a body) is the running run of the mocks; a listing has none
  "/api/v1/runs": (body: string) => (body ? { id: RUN_ID, job: "orders-daily", status: "QUEUE" } : runs()),
  [`/api/v1/runs/${RUN_ID}`]: () => runDetail(),
  [`/api/v1/runs/${FAILED_RUN_ID}`]: () => failedRunDetail(),
  [`/api/v1/runs/${FAILED_RUN_ID}/attempts`]: () => failedRunAttempts(),
  [`/api/v1/runs/${FAILED_RUN_ID}/checkpoints`]: [],
  [`/api/v1/runs/${FAILED_RUN_ID}/metrics`]: { elapsedMs: 61_000, rowsRead: 120_000, rowsWritten: 118_200, nodes: [] },
  [`/api/v1/runs/${FAILED_RUN_ID}/rollback`]: () => ({ ...runs().runs[1], status: "ROLLING_BACK" }),
  [`/api/v1/runs/${RUN_ID}/metrics`]: () => runMetrics(),
  [`/api/v1/runs/${RUN_ID}/analysis`]: () => runAnalysis(),
  [`/api/v1/runs/${RUN_ID}/metrics/history`]: () => runHistory(),
  "/api/v1/version": { version: "0.1.0", connectorApi: "0.1.0", java: "21.0.10+8-LTS" },
  "/api/v1/plugins": {
    plugins: [
      {
        id: "fake",
        name: "Fake",
        version: "0.1.0",
        apiVersion: "0.x",
        description: "Generates rows from a schema, with a controlled rate, disorder and bad records.",
        vendor: "PipeForge",
        license: "MIT",
        components: [{ type: "source", identifier: "fake" }],
        drivers: [],
      },
      {
        id: "console",
        name: "Console",
        version: "0.1.0",
        apiVersion: "0.x",
        description: "Prints rows as a table or as JSON.",
        vendor: "PipeForge",
        license: "MIT",
        components: [{ type: "sink", identifier: "console" }],
        drivers: [],
      },
    ],
    unavailable: [
      { location: "plugins/broken-1.0.0", reason: "Invalid plugin.yaml: provides must list at least one component" },
    ],
  },
  "/api/v1/components/source/fake": FAKE_SOURCE,
  "/api/v1/components/sink/console": CONSOLE_SINK,
  "/api/v1/functions": (_: string, language: string) => (chinese(language) ? FUNCTIONS_ZH : FUNCTIONS_EN),
  "/api/v1/errors": (_: string, language: string) => (chinese(language) ? ERRORS_ZH : ERRORS_EN),
  "/api/v1/expressions/evaluate": evaluate,
  "/api/v1/jobs/schema": JOB_SCHEMA,
  "/api/v1/jobs/validate": validate,
  "/api/v1/explain": explain,
  "/api/v1/jobs/preview": (body: string) => preview(body),
};

/**
 * Answers /api requests from `answers`: a body, a status number (an error object with that status),
 * or a function of the request body and its Accept-Language returning the answer. An answer with a
 * `status` is sent with that status, without the field.
 */
export async function mockServer(page: Page, answers: Record<string, unknown> = SERVER) {
  // every page starts from the same cluster
  drained.clear();
  drained.add("worker-3");
  await page.route("**/api/**", async (route) => {
    const request = route.request();
    const handler = answers[new URL(request.url()).pathname];
    const language = (await request.allHeaders())["accept-language"] ?? "en-US";
    const answer =
      typeof handler === "function"
        ? (handler as (body: string, language: string, url: URL) => unknown)(
            request.postData() ?? "",
            language,
            new URL(request.url()),
          )
        : handler;
    if (typeof answer === "number") {
      await route.fulfill({ status: answer, json: { code: "PF-SYS-0001", message: "down" } });
    } else if (answer === undefined) {
      await route.fulfill({ status: 404, json: { code: "PF-CONF-0007", message: "no endpoint" } });
    } else if (
      typeof answer === "object" &&
      answer !== null &&
      typeof (answer as { status?: unknown }).status === "number"
    ) {
      const { status, ...json } = answer as { status: number };
      await route.fulfill({ status, json });
    } else {
      await route.fulfill({ json: answer });
    }
  });
}
