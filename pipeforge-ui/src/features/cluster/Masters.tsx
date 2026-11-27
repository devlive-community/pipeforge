/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import type { ClusterView } from "@pipeforge/client";
import { formatTime } from "@/features/runs/format";
import { useT } from "@/i18n";
import { usePreferences } from "@/state/preferences";
import { Badge, Card, DescriptionList, type BadgeTone } from "@/ui";

type Role = "LEADER" | "STANDBY" | "UNREACHABLE";

const TONES: Record<Role, BadgeTone> = { LEADER: "success", STANDBY: "neutral", UNREACHABLE: "danger" };

/** The seconds from `iso` to `now`, never below 0; null without a time. */
export function secondsSince(iso: string | null | undefined, now: number): number | null {
  if (!iso) return null;
  return Math.max(0, Math.round((now - Date.parse(iso)) / 1000));
}

/**
 * The masters of the cluster: the leader with its version, every configured master with whether it
 * leads, stands by or does not answer, and the lease of the leader in the metastore.
 */
export function MastersCard({ view, now = Date.now() }: { view: ClusterView; now?: number }) {
  const t = useT();
  const language = usePreferences((s) => s.language);
  // a server before masters were listed names only the leader
  const masters =
    view.masters && view.masters.length > 0
      ? view.masters
      : [{ address: view.master?.address ?? "", role: "LEADER" as const }];
  const lease = view.leadership;
  const renewed = secondsSince(lease?.renewedAt, now);
  return (
    <Card title={t("cluster.master")}>
      <ul aria-label={t("cluster.masters.list")} className="mb-3 space-y-1.5">
        {masters.map((master) => {
          const role = (master.role ?? "UNREACHABLE") as Role;
          return (
            <li key={master.address} className="text-sm">
              <div className="flex items-center justify-between gap-2">
                <span className="truncate font-mono text-xs text-fg">{master.address}</span>
                <Badge tone={TONES[role]}>{t(`cluster.masters.roles.${role}`)}</Badge>
              </div>
              {master.problem ? <p className="mt-0.5 text-xs text-danger wrap-anywhere">{master.problem}</p> : null}
            </li>
          );
        })}
      </ul>
      <DescriptionList
        items={[
          { label: t("cluster.version"), value: view.master?.version ?? "–" },
          { label: t("cluster.protocol"), value: view.master?.protocol ?? "–" },
          { label: t("cluster.started"), value: formatTime(view.master?.startedAt, language) },
          ...(lease
            ? [
                { label: t("cluster.masters.epoch"), value: <span className="tabular-nums">{lease.epoch}</span> },
                { label: t("cluster.masters.leadingSince"), value: formatTime(lease.acquiredAt, language) },
                {
                  label: t("cluster.masters.renewed"),
                  value: <span className="tabular-nums">{t("cluster.ago", { seconds: renewed ?? 0 })}</span>,
                },
              ]
            : []),
        ]}
      />
      {lease?.released ? (
        <p role="status" className="mt-3 text-sm text-warning">
          {t("cluster.masters.released")}
        </p>
      ) : !lease && masters.length > 1 ? (
        <p className="mt-3 text-xs text-fg-muted">{t("cluster.masters.noLease")}</p>
      ) : null}
    </Card>
  );
}
