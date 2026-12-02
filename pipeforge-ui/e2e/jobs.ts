/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

// Jobs shared by the browser tests and the screenshots.

import { EXAMPLE_JOB } from "../src/features/job-editor/example";

/** The example job with a computed column in its field mapper and a comment to keep. */
export const MAPPED_JOB = EXAMPLE_JOB.replace(
  "  - id: rename\n    type: field-mapper\n",
  '  - id: rename           # tidy the columns\n    type: field-mapper\n    mapping:\n      - { expr: "UPPER(name)", to: loud }\n',
);

/** The job of the screenshot: a rename, a computed and retyped column, a constant and snake case. */
export const MAPPED_SHOT = EXAMPLE_JOB.replace(
  "  - id: rename\n    type: field-mapper\n",
  [
    "  - id: rename",
    "    type: field-mapper",
    "    mapping:",
    "      - { from: id, to: order_id }",
    '      - { from: amount, expr: "amount * 100", to: amount_cents, type: "DECIMAL(14, 2)" }',
    '      - { value: "shop", to: source_system }',
    "    name-case: snake",
    "",
  ].join("\n"),
);

/** The job of the rules screenshot: rules for many tables and columns every table gets. */
export const RULES_SHOT = EXAMPLE_JOB.replace(
  "  - id: rename\n    type: field-mapper\n",
  [
    "  - id: rename",
    "    type: field-mapper",
    "    rules:",
    '      - { match-column: "^(name)$", to: "customer_${1}" }',
    '      - { match-table: "demo\\\\.log_.*", match-column: "^raw_.*", drop: true }',
    '      - { match-type: "TINYINT(1)", type: BOOLEAN }',
    "    add-columns:",
    '      _source_table: "${table}"',
    '      _synced_at: "${run:start-time}"',
    "",
  ].join("\n"),
);

/** The job of the recovery screenshot: frequent checkpoints, backed-off restarts and run retries. */
export const RECOVERY_SHOT = EXAMPLE_JOB.replace(
  "  parallelism: 2\n",
  [
    "  parallelism: 2",
    "  checkpoint.interval: 30s",
    "  checkpoint.retained: 5",
    "  restart.strategy: exponential-backoff",
    "  restart.initial: 2s",
    "  retry.attempts: 2",
    "  retry.resume: checkpoint",
    "  timeout.run: 2h",
    "",
  ].join("\n"),
);

/** The job of the sink rollback screenshot: a PostgreSQL sink that rolls back through a staging table. */
export const ROLLBACK_SHOT = EXAMPLE_JOB.replace(
  "  - id: print\n    type: console\n",
  [
    "  - id: print",
    "    type: jdbc-postgres",
    "    url: jdbc:postgresql://dw.example.com:5432/dw",
    "    table: dw.orders",
    "    on-failure: rollback",
    "    rollback.strategy: staging-swap",
    "    rollback.keep-staging: 12h",
    "",
  ].join("\n"),
);

/** The job of the schema screenshot: the example into a PostgreSQL table that the sink creates. */
export const SCHEMA_SHOT = EXAMPLE_JOB.replace(
  "  - id: print\n    type: console\n",
  [
    "  - id: print",
    "    type: jdbc-postgres",
    "    url: jdbc:postgresql://dw.example.com:5432/dw",
    "    table: dw.orders",
    "    type-hints.columns: { dw.orders.name: varchar(10) }",
    "    type.lossy: warn",
    "",
  ].join("\n"),
);
