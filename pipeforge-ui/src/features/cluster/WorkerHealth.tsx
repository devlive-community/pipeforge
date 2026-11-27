/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import type { WorkerHealth } from "@pipeforge/client";
import { Link } from "react-router";
import { formatBytes, formatCount } from "@/features/runs/format";
import { useT } from "@/i18n";
import { usePreferences } from "@/state/preferences";
import { Badge, Tooltip, type BadgeTone } from "@/ui";
import { cx } from "@/ui/cx";

/** A run's disk use from this share of its quota on is a warning, and from {@link DISK_DANGER} a danger. */
export const DISK_WARNING = 80;
export const DISK_DANGER = 95;

/** The heap line of a worker without a heap guard: the default pause line of the guard. */
const DEFAULT_PAUSE = 85;

export type Level = "ok" | "warning" | "danger";

/** How full the heap is: a warning at the guard's pause line, a danger at its failure line. */
export function heapLevel(health: WorkerHealth): Level {
  const percent = health.heapPercent ?? 0;
  const guard = health.heapGuard;
  const pause = guard?.enabled ? (guard.pausePercent ?? DEFAULT_PAUSE) : DEFAULT_PAUSE;
  const fail = guard?.enabled ? (guard.failPercent ?? 100) : 100;
  if (percent >= fail) return "danger";
  return percent >= pause ? "warning" : "ok";
}

/** How close a run is to the disk quota; always ok without a quota. */
export function diskLevel(quotaPercent: number | null | undefined): Level {
  if (quotaPercent == null) return "ok";
  if (quotaPercent >= DISK_DANGER) return "danger";
  return quotaPercent >= DISK_WARNING ? "warning" : "ok";
}

/** What needs a look on a worker, most serious first: the heap, a held-back run, leaks, the disk. */
export function healthWarnings(health: WorkerHealth | null | undefined): { id: string; level: Level }[] {
  if (!health) return [];
  const warnings: { id: string; level: Level }[] = [];
  const heap = heapLevel(health);
  if (heap !== "ok") warnings.push({ id: "heap", level: heap });
  if (health.heapGuard?.pausedRun) warnings.push({ id: "paused", level: "warning" });
  if ((health.leakedClassLoaders ?? 0) > 0) warnings.push({ id: "leaks", level: "warning" });
  const disk = (health.runs ?? []).map((run) => diskLevel(run.quotaPercent));
  if (disk.includes("danger")) warnings.push({ id: "disk", level: "danger" });
  else if (disk.includes("warning")) warnings.push({ id: "disk", level: "warning" });
  return warnings.sort((a, b) => (a.level === b.level ? 0 : a.level === "danger" ? -1 : 1));
}

const TONES: Record<Level, BadgeTone> = { ok: "neutral", warning: "warning", danger: "danger" };
const BARS: Record<Level, string> = { ok: "bg-primary", warning: "bg-warning", danger: "bg-danger" };
const TEXT: Record<Level, string> = { ok: "text-fg-muted", warning: "text-warning", danger: "text-danger" };

/** The badges of what needs a look on a worker, for the head of its card. */
export function HealthBadges({ health }: { health: WorkerHealth | null | undefined }) {
  const t = useT();
  return (
    <>
      {healthWarnings(health).map((warning) => (
        <Badge key={warning.id} tone={TONES[warning.level]}>
          {warning.id === "heap"
            ? t("cluster.health.badges.heap", { percent: health?.heapPercent ?? 0 })
            : t(`cluster.health.badges.${warning.id as "paused" | "leaks" | "disk"}`)}
        </Badge>
      ))}
    </>
  );
}

/** A bar of `percent` out of 100, with ticks at `marks`. */
function Bar({
  percent,
  level,
  label,
  marks = [],
}: {
  percent: number;
  level: Level;
  label: string;
  marks?: number[];
}) {
  return (
    <div
      role="meter"
      aria-label={label}
      aria-valuemin={0}
      aria-valuemax={100}
      aria-valuenow={percent}
      className="relative h-2 overflow-hidden rounded-full bg-surface-3"
    >
      <div className={cx("h-full rounded-full", BARS[level])} style={{ width: `${Math.min(100, percent)}%` }} />
      {marks.map((mark) => (
        <span
          key={mark}
          aria-hidden="true"
          className="absolute inset-y-0 w-px bg-fg-muted/60"
          style={{ left: `${mark}%` }}
        />
      ))}
    </div>
  );
}

/** A run ID, short and linked to the run. */
function RunLink({ run }: { run: string }) {
  return (
    <Tooltip content={run}>
      <Link to={`/runs/${run}`} className="font-mono text-xs text-primary hover:underline">
        {run.length > 12 ? `${run.slice(0, 8)}…` : run}
      </Link>
    </Tooltip>
  );
}

/**
 * How a worker is doing at its last heartbeat: its heap against the lines of the heap guard, what
 * the guard did, the plugin class loaders that leaked and what each run holds on its disk.
 */
export function HealthSection({ worker, health }: { worker: string; health: WorkerHealth | null | undefined }) {
  const t = useT();
  const language = usePreferences((s) => s.language);
  if (!health) {
    return (
      <section aria-label={t("cluster.health.title", { worker })} className="mt-4 border-t border-border pt-3">
        <h3 className="text-sm font-semibold text-fg">{t("cluster.health.heading")}</h3>
        <p className="mt-1 text-sm text-fg-muted">{t("cluster.health.unknown")}</p>
      </section>
    );
  }
  const guard = health.heapGuard;
  const heap = heapLevel(health);
  const leaks = health.recentLeaks ?? [];
  const runs = health.runs ?? [];
  return (
    <section aria-label={t("cluster.health.title", { worker })} className="mt-4 space-y-4 border-t border-border pt-3">
      <h3 className="text-sm font-semibold text-fg">{t("cluster.health.heading")}</h3>

      <div>
        <div className="mb-1 flex items-baseline justify-between gap-2 text-sm">
          <span className="text-fg">{t("cluster.health.heap")}</span>
          <span className={cx("tabular-nums", TEXT[heap])}>
            {t("cluster.health.heapValue", {
              percent: health.heapPercent ?? 0,
              used: formatBytes(health.heapUsedBytes, language),
              max: formatBytes(health.heapMaxBytes, language),
            })}
          </span>
        </div>
        <Bar
          percent={health.heapPercent ?? 0}
          level={heap}
          label={t("cluster.health.heapBar", { worker })}
          marks={guard?.enabled ? [guard.pausePercent ?? 0, guard.failPercent ?? 0] : []}
        />
        <p className="mt-1.5 text-xs text-fg-muted">
          {guard?.enabled
            ? t("cluster.health.guard", {
                pause: guard.pausePercent ?? 0,
                fail: guard.failPercent ?? 0,
                pauses: formatCount(guard.pauses, language),
                failures: formatCount(guard.failures, language),
              })
            : t("cluster.health.guardOff")}
        </p>
        {guard?.pausedRun ? (
          <p className="mt-1 text-xs text-warning">
            {t("cluster.health.paused")} <RunLink run={guard.pausedRun} />
          </p>
        ) : null}
      </div>

      <div>
        <div className="flex items-baseline justify-between gap-2 text-sm">
          <span className="text-fg">{t("cluster.health.leaks")}</span>
          <span className={cx("tabular-nums", (health.leakedClassLoaders ?? 0) > 0 ? "text-warning" : "text-fg-muted")}>
            {formatCount(health.leakedClassLoaders, language)}
          </span>
        </div>
        {leaks.length > 0 ? (
          <ul aria-label={t("cluster.health.leakList", { worker })} className="mt-1.5 space-y-1.5">
            {leaks.map((leak, index) => (
              <li key={`${leak.run}-${index}`} className="rounded-control bg-surface-2 px-2 py-1.5 text-xs">
                <span className="font-mono text-fg">{leak.plugin}</span>{" "}
                <span className="text-fg-muted">{t("cluster.health.leakOf")}</span> <RunLink run={leak.run ?? ""} />
                <p className="mt-0.5 wrap-anywhere text-fg-muted">
                  {(leak.holders ?? []).length > 0 ? (leak.holders ?? []).join("; ") : t("cluster.health.noHolder")}
                </p>
              </li>
            ))}
          </ul>
        ) : (
          <p className="mt-1 text-xs text-fg-muted">{t("cluster.health.noLeaks")}</p>
        )}
      </div>

      <div>
        <div className="flex items-baseline justify-between gap-2 text-sm">
          <span className="text-fg">{t("cluster.health.disk")}</span>
          <span className="text-xs text-fg-muted">
            {health.diskQuotaBytes != null
              ? t("cluster.health.quota", { quota: formatBytes(health.diskQuotaBytes, language) })
              : t("cluster.health.noQuota")}
          </span>
        </div>
        {runs.length > 0 ? (
          <ul aria-label={t("cluster.health.diskList", { worker })} className="mt-1.5 space-y-2">
            {runs.map((run) => {
              const level = diskLevel(run.quotaPercent);
              return (
                <li key={run.run} className="text-xs">
                  <div className="mb-1 flex items-baseline justify-between gap-2">
                    <RunLink run={run.run ?? ""} />
                    <span className={cx("tabular-nums", TEXT[level])}>
                      {run.quotaPercent != null
                        ? t("cluster.health.diskValue", {
                            used: formatBytes(run.usedBytes, language),
                            percent: run.quotaPercent,
                          })
                        : formatBytes(run.usedBytes, language)}
                    </span>
                  </div>
                  {run.quotaPercent != null ? (
                    <Bar
                      percent={run.quotaPercent}
                      level={level}
                      label={t("cluster.health.diskBar", { run: run.run ?? "" })}
                    />
                  ) : null}
                </li>
              );
            })}
          </ul>
        ) : (
          <p className="mt-1 text-xs text-fg-muted">{t("cluster.health.noRuns")}</p>
        )}
      </div>
    </section>
  );
}
