/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import type { AttemptRollback, RunAttempt, RunState } from "@pipeforge/client";
import { useEffect, useState } from "react";
import { useRunAttempts } from "@/api/queries";
import { formatCount, formatDuration, formatTime } from "@/features/runs/format";
import { RunStateBadge } from "@/features/runs/RunsPage";
import { useT } from "@/i18n";
import { usePreferences } from "@/state/preferences";
import { Badge, Card, Empty, Icon, type BadgeTone } from "@/ui";
import { LoadingPanel } from "@/ui/LoadingPanel";

/** How long until `at`, never below zero; null without a time. */
export function timeUntil(at: string | null | undefined, now: number): number | null {
  return at ? Math.max(0, Date.parse(at) - now) : null;
}

/** How long an attempt ran: what its metrics say, else from its start to its end. */
export function attemptDuration(attempt: RunAttempt): number | null {
  if (attempt.elapsedMs !== undefined && attempt.elapsedMs !== null) return attempt.elapsedMs;
  if (!attempt.startedAt || !attempt.endedAt) return null;
  return Date.parse(attempt.endedAt) - Date.parse(attempt.startedAt);
}

const ROLLBACK_TONES: Record<string, BadgeTone> = { IN_PROGRESS: "warning", SUCCEEDED: "success", FAILED: "danger" };

/** How long a rollback took, or has been taking until `now`. */
export function rollbackDuration(rollback: AttemptRollback, now: number): number | null {
  if (!rollback.startedAt) return null;
  return (rollback.endedAt ? Date.parse(rollback.endedAt) : now) - Date.parse(rollback.startedAt);
}

/** The rollbacks of an attempt, oldest first: how each was started, how it ended and how long it took. */
function Rollbacks({ attempt, now }: { attempt: RunAttempt; now: number }) {
  const t = useT();
  const language = usePreferences((s) => s.language);
  const rollbacks = attempt.rollbacks ?? [];
  if (rollbacks.length === 0) return null;
  return (
    <div className="mt-3 border-t border-border pt-3">
      <div className="flex flex-wrap items-baseline gap-x-3">
        <h4 className="text-xs font-semibold text-fg">{t("runDetail.attempts.rollbacks")}</h4>
        <span className="text-xs text-fg-muted">
          {t("runDetail.attempts.rollbackTotal", {
            count: rollbacks.length,
            duration: formatDuration(attempt.rollbackDurationMs ?? null),
          })}
        </span>
      </div>
      <ol
        aria-label={t("runDetail.attempts.rollbackCaption", { attempt: attempt.attempt ?? 0 })}
        className="mt-2 space-y-2"
      >
        {rollbacks.map((rollback, index) => {
          const result = rollback.result ?? "IN_PROGRESS";
          return (
            <li key={`${rollback.startedAt ?? ""}-${index}`} className="text-sm">
              <div className="flex flex-wrap items-center gap-x-3 gap-y-1">
                <Badge tone={ROLLBACK_TONES[result] ?? "neutral"}>
                  {t(`runDetail.attempts.rollbackResult.${result as "SUCCEEDED"}`)}
                </Badge>
                <span className="text-fg-muted">
                  {rollback.byHand ? t("runDetail.attempts.byHand") : t("runDetail.attempts.automatic")}
                </span>
                <span className="text-fg-muted">
                  {formatTime(rollback.startedAt, language)}
                  {rollback.endedAt ? ` → ${formatTime(rollback.endedAt, language)}` : ""}
                </span>
                <span className="tabular-nums text-fg">{formatDuration(rollbackDuration(rollback, now))}</span>
              </div>
              {rollback.error ? <p className="mt-1 text-sm text-danger">{rollback.error}</p> : null}
            </li>
          );
        })}
      </ol>
    </div>
  );
}

/** The clock, once a second while `ticking`. */
function useNow(ticking: boolean): number {
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    if (!ticking) return;
    const timer = window.setInterval(() => setNow(Date.now()), 1000);
    return () => window.clearInterval(timer);
  }, [ticking]);
  return now;
}

/** The attempts of a run, newest first: when each started and ended, why it ended and what it did. */
export function AttemptsTab({ id, live }: { id: string; live: boolean }) {
  const t = useT();
  const language = usePreferences((s) => s.language);
  const attempts = useRunAttempts(id, live);
  const list = attempts.data ?? [];
  const waiting = list.find((attempt) => attempt.retryAt);
  const rolling = list.some((attempt) => (attempt.rollbacks ?? []).some((r) => r.result === "IN_PROGRESS"));
  const now = useNow(Boolean(waiting) || rolling);
  if (attempts.isPending) return <LoadingPanel className="min-h-32" />;
  if (attempts.isError) {
    return (
      <Card>
        <p className="text-sm text-danger">{t("runDetail.attempts.failed", { message: attempts.error.message })}</p>
      </Card>
    );
  }
  if (list.length === 0) {
    return (
      <Card>
        <Empty icon="history" title={t("runDetail.attempts.none")} />
      </Card>
    );
  }
  const left = timeUntil(waiting?.retryAt, now);
  return (
    <div className="space-y-4">
      {waiting ? (
        <Card>
          <div role="timer" aria-live="off" className="flex items-center gap-3 text-sm">
            <Icon name="refresh" className="text-warning" />
            <span className="text-fg">
              {left === 0
                ? t("runDetail.attempts.startingNow", { attempt: (waiting.attempt ?? 0) + 1 })
                : t("runDetail.attempts.nextIn", {
                    attempt: (waiting.attempt ?? 0) + 1,
                    left: formatDuration(left),
                    at: formatTime(waiting.retryAt, language),
                  })}
            </span>
          </div>
        </Card>
      ) : null}
      <ol aria-label={t("runDetail.attempts.caption")} className="space-y-3">
        {[...list].reverse().map((attempt) => (
          <li key={attempt.attempt}>
            <Card>
              <div className="flex flex-wrap items-center gap-x-3 gap-y-1">
                <h3 className="text-sm font-semibold text-fg">
                  {t("runDetail.attempts.title", { attempt: attempt.attempt ?? 0 })}
                </h3>
                <RunStateBadge state={attempt.status as RunState} />
                <span className="text-sm text-fg-muted">
                  {formatTime(attempt.startedAt, language)}
                  {attempt.endedAt ? ` → ${formatTime(attempt.endedAt, language)}` : ""}
                </span>
              </div>
              <dl className="mt-3 grid grid-cols-2 gap-x-6 gap-y-2 text-sm sm:grid-cols-5">
                {[
                  [t("runDetail.attempts.duration"), formatDuration(attemptDuration(attempt))],
                  [t("runDetail.attempts.read"), formatCount(attempt.rowsRead, language)],
                  [t("runDetail.attempts.written"), formatCount(attempt.rowsWritten, language)],
                  [t("runDetail.attempts.dirty"), formatCount(attempt.rowsDirty, language)],
                ].map(([label, value]) => (
                  <div key={label}>
                    <dt className="text-xs text-fg-muted">{label}</dt>
                    <dd className="tabular-nums text-fg">{value}</dd>
                  </div>
                ))}
                <div className="col-span-2 sm:col-span-1">
                  <dt className="text-xs text-fg-muted">{t("runDetail.attempts.from")}</dt>
                  {attempt.restorePath ? (
                    <dd className="break-all font-mono text-xs text-fg">{attempt.restorePath}</dd>
                  ) : (
                    <dd className="text-fg">{t("runDetail.attempts.fromStart")}</dd>
                  )}
                </div>
              </dl>
              {attempt.error ? (
                <p className="mt-3 text-sm text-danger">
                  <span className="font-mono text-xs">{attempt.error.code}</span> {attempt.error.message}
                </p>
              ) : null}
              <Rollbacks attempt={attempt} now={now} />
            </Card>
          </li>
        ))}
      </ol>
    </div>
  );
}
