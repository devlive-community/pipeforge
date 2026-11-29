--
-- Copyright (c) 2026 devlive-community/pipeforge
--
-- Licensed under the MIT License. See the LICENSE file in the
-- project root for full license text.
--
-- Expand migration 6: the schema registry, written by the master. Every source and sink table of
-- a job has its versions in schema_registry; a run that finds a table as it was registers no new
-- version. table_key is the SHA-256 (hex) of the job, node, side and table, which keeps the key
-- short. job_run_schema records the version of each table a run started with. change_event_json
-- and checkpoint_id stay empty until schemas evolve. Only additions: the previous version ignores
-- them. Times are UTC.

CREATE TABLE schema_registry (
    table_key         CHAR(64)      NOT NULL,
    version           INT           NOT NULL,
    job_name          VARCHAR(255)  NOT NULL,
    node_id           VARCHAR(255)  NOT NULL,
    side              VARCHAR(8)    NOT NULL,
    table_name        VARCHAR(1024) NOT NULL,
    fingerprint       CHAR(64)      NOT NULL,
    schema_json       LONGTEXT      NOT NULL,
    change_event_json LONGTEXT,
    applied_at        DATETIME(3)   NOT NULL,
    run_id            VARCHAR(64)   NOT NULL,
    checkpoint_id     BIGINT,
    PRIMARY KEY (table_key, version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE INDEX schema_registry_job ON schema_registry (job_name);

CREATE TABLE job_run_schema (
    run_id            VARCHAR(64)   NOT NULL,
    table_key         CHAR(64)      NOT NULL,
    version           INT           NOT NULL,
    registered_at     DATETIME(3)   NOT NULL,
    PRIMARY KEY (run_id, table_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
