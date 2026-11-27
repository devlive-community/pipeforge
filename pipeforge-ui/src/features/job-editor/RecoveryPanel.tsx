/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import { useMemo } from "react";
import { readEnvOptions, setEnvOption } from "@/features/field-mapping/yamlEdit";
import { useT, type MessageKey } from "@/i18n";
import { OptionForm, type OptionField } from "@/ui";
import type { SchemaInfo } from "./schema";

/** The groups of recovery settings, in the order they are shown. */
export const RECOVERY_GROUPS = ["checkpoint", "restart", "retry", "timeout"] as const;
export type RecoveryGroup = (typeof RECOVERY_GROUPS)[number];

interface Setting {
  key: string;
  group: RecoveryGroup;
  type: "boolean" | "int" | "double" | "duration" | "enum" | "codes";
  min?: number;
  max?: number;
  values?: string[];
  /** The id of its help text under editor.recovery.help. */
  help: string;
  /** Whether it applies, from what the job sets; always when left out. */
  when?: (env: Record<string, unknown>) => boolean;
}

const STRATEGIES = ["none", "fixed-delay", "exponential-backoff", "failure-rate"];

const checkpointsOn = (env: Record<string, unknown>) => env["checkpoint.enabled"] !== false;
const strategy = (env: Record<string, unknown>) => String(env["restart.strategy"] ?? "fixed-delay");
const restartsWith =
  (...strategies: string[]) =>
  (env: Record<string, unknown>) =>
    strategies.includes(strategy(env));
const retries = (env: Record<string, unknown>) => Number(env["retry.attempts"] ?? 0) > 0;

/** The env settings of checkpoints, restarts, retries and timeouts the form edits. */
export const RECOVERY_SETTINGS: Setting[] = [
  { key: "checkpoint.enabled", group: "checkpoint", type: "boolean", help: "checkpointEnabled" },
  {
    key: "checkpoint.interval",
    group: "checkpoint",
    type: "duration",
    help: "checkpointInterval",
    when: checkpointsOn,
  },
  { key: "checkpoint.timeout", group: "checkpoint", type: "duration", help: "checkpointTimeout", when: checkpointsOn },
  {
    key: "checkpoint.min-pause",
    group: "checkpoint",
    type: "duration",
    help: "checkpointMinPause",
    when: checkpointsOn,
  },
  {
    key: "checkpoint.max-concurrent",
    group: "checkpoint",
    type: "int",
    min: 1,
    max: 16,
    help: "checkpointMaxConcurrent",
    when: checkpointsOn,
  },
  {
    key: "checkpoint.tolerable-failures",
    group: "checkpoint",
    type: "int",
    min: 0,
    help: "checkpointTolerableFailures",
    when: checkpointsOn,
  },
  {
    key: "checkpoint.retained",
    group: "checkpoint",
    type: "int",
    min: 1,
    max: 1000,
    help: "checkpointRetained",
    when: checkpointsOn,
  },
  {
    key: "checkpoint.externalized",
    group: "checkpoint",
    type: "enum",
    values: ["retain-on-cancellation", "delete-on-cancellation"],
    help: "checkpointExternalized",
    when: checkpointsOn,
  },
  {
    key: "checkpoint.on-finish",
    group: "checkpoint",
    type: "boolean",
    help: "checkpointOnFinish",
    when: checkpointsOn,
  },
  { key: "restart.strategy", group: "restart", type: "enum", values: STRATEGIES, help: "restartStrategy" },
  {
    key: "restart.attempts",
    group: "restart",
    type: "int",
    min: 0,
    help: "restartAttempts",
    when: restartsWith("fixed-delay"),
  },
  {
    key: "restart.delay",
    group: "restart",
    type: "duration",
    help: "restartDelay",
    when: restartsWith("fixed-delay", "failure-rate"),
  },
  {
    key: "restart.initial",
    group: "restart",
    type: "duration",
    help: "restartInitial",
    when: restartsWith("exponential-backoff"),
  },
  {
    key: "restart.max",
    group: "restart",
    type: "duration",
    help: "restartMax",
    when: restartsWith("exponential-backoff"),
  },
  {
    key: "restart.multiplier",
    group: "restart",
    type: "double",
    min: 1,
    help: "restartMultiplier",
    when: restartsWith("exponential-backoff"),
  },
  {
    key: "restart.reset-after",
    group: "restart",
    type: "duration",
    help: "restartResetAfter",
    when: restartsWith("exponential-backoff"),
  },
  {
    key: "restart.max-failures",
    group: "restart",
    type: "int",
    min: 1,
    help: "restartMaxFailures",
    when: restartsWith("failure-rate"),
  },
  {
    key: "restart.interval",
    group: "restart",
    type: "duration",
    help: "restartInterval",
    when: restartsWith("failure-rate"),
  },
  { key: "retry.attempts", group: "retry", type: "int", min: 0, help: "retryAttempts" },
  { key: "retry.backoff.initial", group: "retry", type: "duration", help: "retryInitial", when: retries },
  { key: "retry.backoff.max", group: "retry", type: "duration", help: "retryMax", when: retries },
  {
    key: "retry.backoff.multiplier",
    group: "retry",
    type: "double",
    min: 1,
    max: 1000,
    help: "retryMultiplier",
    when: retries,
  },
  { key: "retry.on", group: "retry", type: "codes", help: "retryOn", when: retries },
  {
    key: "retry.resume",
    group: "retry",
    type: "enum",
    values: ["auto", "checkpoint", "restart"],
    help: "retryResume",
    when: retries,
  },
  { key: "retry.within", group: "retry", type: "duration", help: "retryWithin", when: retries },
  { key: "timeout.run", group: "timeout", type: "duration", help: "timeoutRun" },
  { key: "timeout.queue", group: "timeout", type: "duration", help: "timeoutQueue" },
  {
    key: "timeout.action",
    group: "timeout",
    type: "enum",
    values: ["cancel", "savepoint"],
    help: "timeoutAction",
    when: (env) => env["timeout.run"] !== undefined,
  },
];

/** The settings of `group` that apply to what the job sets, e.g. only the waits of its restart strategy. */
export function applicableSettings(group: RecoveryGroup, env: Record<string, unknown>): Setting[] {
  return RECOVERY_SETTINGS.filter((s) => s.group === group && (s.when?.(env) ?? true));
}

/** A list of error categories and codes as typed: separated by commas or spaces. */
export function codesOf(text: unknown): string[] | undefined {
  if (text === undefined) return undefined;
  if (Array.isArray(text)) return text.map(String);
  const codes = String(text)
    .split(/[\s,]+/)
    .map((c) => c.trim())
    .filter(Boolean);
  return codes.length === 0 ? undefined : codes;
}

/**
 * The checkpoint, restart strategy, run-level retry and timeout settings of the job, edited in
 * place: each change is written into env, keeping the rest of the text as written. Only the
 * settings that apply are shown, e.g. the waits of the chosen restart strategy.
 */
export function RecoveryPanel({
  definition,
  info,
  onChange,
}: {
  definition: string;
  info: SchemaInfo | null;
  onChange: (definition: string) => void;
}) {
  const t = useT();
  const env = useMemo(() => readEnvOptions(definition), [definition]);
  const defaults = useMemo(
    () => Object.fromEntries((info?.env ?? []).map((field) => [field.key, field.defaultValue])),
    [info],
  );
  const labels = {
    requirement: { optional: t("plugins.requirement.optional") },
    defaultValue: t("plugins.default"),
    range: t("plugins.range"),
    values: t("plugins.values"),
    sensitive: t("plugins.sensitive"),
    deprecated: t("plugins.deprecated"),
    since: t("plugins.since"),
    editing: {
      field: t("editor.optionEditor.field"),
      unset: t("editor.optionEditor.unset"),
      editInText: t("editor.optionEditor.editInText"),
      notANumber: t("editor.optionEditor.notANumber"),
      notAnInteger: t("editor.optionEditor.notAnInteger"),
      outOfRange: t("editor.optionEditor.outOfRange"),
    },
  };

  const write = (setting: Setting, value: unknown) => {
    if (setting.type === "codes") {
      onChange(setEnvOption(definition, setting.key, codesOf(value)));
      return;
    }
    onChange(setEnvOption(definition, setting.key, typeof value === "string" ? value.trim() : value));
  };

  return (
    <div className="space-y-4 pt-3">
      <p className="text-xs text-fg-muted">{t("editor.recovery.hint")}</p>
      {RECOVERY_GROUPS.map((group) => {
        const settings = applicableSettings(group, env);
        const options: OptionField[] = settings.map((setting) => ({
          key: setting.key,
          // durations and codes are typed as text; the type says how
          type: setting.type === "codes" ? "list<string>" : setting.type,
          requirement: "optional",
          description: t(`editor.recovery.help.${setting.help}` as MessageKey),
          defaultValue: setting.type === "codes" ? codesOf(defaults[setting.key])?.join(", ") : defaults[setting.key],
          min: setting.min,
          max: setting.max,
          values: setting.values,
        }));
        const values = Object.fromEntries(
          settings
            .filter((s) => env[s.key] !== undefined)
            .map((s) => [s.key, s.type === "codes" ? (codesOf(env[s.key]) ?? []).join(", ") : env[s.key]]),
        );
        return (
          <section key={group} aria-labelledby={`recovery-${group}`}>
            <div className="editor-options-heading">
              <h3 id={`recovery-${group}`}>{t(`editor.recovery.groups.${group}`)}</h3>
            </div>
            <p className="mb-2 text-xs text-fg-muted">{t(`editor.recovery.about.${group}`)}</p>
            <OptionForm
              className="editor-option-fields"
              hideOptional
              options={options}
              values={values}
              labels={labels}
              empty={t("plugins.noOptions")}
              onChange={(key, value) => {
                const setting = settings.find((s) => s.key === key);
                if (setting) write(setting, value);
              }}
            />
          </section>
        );
      })}
    </div>
  );
}
