/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import { ApiError, type RunMetrics, type RunState } from "@pipeforge/client";
import { Link, useParams, useSearchParams } from "react-router";
import { useRun, useRunAnalysis, useRunHistory, useRunMetrics } from "@/api/queries";
import { LineChart } from "@/charts";
import { formatBytes, formatCount, formatDuration, formatTime, runDuration } from "@/features/runs/format";
import { RunStateBadge } from "@/features/runs/RunsPage";
import { useT } from "@/i18n";
import { usePreferences } from "@/state/preferences";
import { Card, DescriptionList, Empty, PageHeader, Table, Tabs } from "@/ui";
import { LoadingPanel } from "@/ui/LoadingPanel";
import { progressOf, rates, waitShare, type RunAnalysis } from "./analysis";
import { AttemptsTab } from "./AttemptsTab";
import { BottleneckCard } from "./Bottleneck";
import { CheckpointsTab } from "./CheckpointsTab";
import { LogsTab } from "./LogsTab";
import { PlanTab } from "./PlanTab";
import { RunControls } from "./RunControls";
import { SplitsTab } from "./SplitsTab";
import { TablesTab } from "./TablesTab";

const TERMINAL: RunState[] = ["SUCCESS", "FAILED", "CANCELLED", "TIMEOUT"];

/** A share from 0 to 1 as a bar with its percentage. */
function ShareBar({ label, share }: { label: string; share: number }) {
  const percent = Math.round(share * 100);
  return (
    <div>
      <div className="flex justify-between text-sm">
        <span className="text-fg-muted">{label}</span>
        <span className="tabular-nums text-fg">{percent}%</span>
      </div>
      <div className="mt-1 h-1.5 overflow-hidden rounded-full bg-surface-3">
        <div className="h-full rounded-full bg-primary" style={{ width: `${percent}%` }} />
      </div>
    </div>
  );
}

function Overview({
  metrics,
  analysis,
  live,
}: {
  metrics: RunMetrics | undefined;
  analysis: RunAnalysis | undefined;
  live: boolean;
}) {
  const t = useT();
  const language = usePreferences((s) => s.language);
  const progress = progressOf(metrics, live);
  return (
    <div className="grid items-start gap-4 lg:grid-cols-2">
      <Card title={t("runDetail.rows")}>
        <DescriptionList
          items={[
            {
              label: t("runDetail.read"),
              value: (
                <span className="tabular-nums">
                  {formatCount(metrics?.rowsRead, language)} ·{" "}
                  {t("runDetail.perSecond", {
                    rate: formatCount(Math.round(metrics?.readRowsPerSecond ?? 0), language),
                  })}
                </span>
              ),
            },
            {
              label: t("runDetail.written"),
              value: (
                <span className="tabular-nums">
                  {formatCount(metrics?.rowsWritten, language)} ·{" "}
                  {t("runDetail.perSecond", {
                    rate: formatCount(Math.round(metrics?.writeRowsPerSecond ?? 0), language),
                  })}
                </span>
              ),
            },
            { label: t("runDetail.inFlight"), value: formatCount(metrics?.rowsInFlight, language) },
            { label: t("runDetail.dirty"), value: formatCount(metrics?.rowsDirty, language) },
          ]}
        />
        <h3 className="mt-4 text-xs font-medium text-fg-muted">{t("runDetail.progress")}</h3>
        {progress ? (
          <div className="mt-1 space-y-1">
            <ShareBar
              label={
                progress.by === "rows"
                  ? t(progress.estimated ? "runDetail.rowsEstimated" : "runDetail.rowsOf", {
                      read: formatCount(progress.done, language),
                      total: formatCount(progress.total, language),
                    })
                  : t("runDetail.splits", { finished: progress.done, total: progress.total })
              }
              share={progress.share}
            />
            {progress.etaMs !== null ? (
              <p className="text-xs text-fg-muted">
                {t(progress.estimated ? "runDetail.etaEstimated" : "runDetail.eta", {
                  time: formatDuration(progress.etaMs),
                })}
              </p>
            ) : null}
          </div>
        ) : (
          <p className="mt-1 text-sm text-fg-muted">{t("runDetail.noSplits")}</p>
        )}
      </Card>
      <Card title={t("runDetail.waits")}>
        {metrics ? (
          <div className="space-y-3">
            <ShareBar label={t("runDetail.readerWait")} share={waitShare(metrics, metrics.readerWaitMs)} />
            <ShareBar label={t("runDetail.writerWait")} share={waitShare(metrics, metrics.writerWaitMs)} />
            <ShareBar label={t("runDetail.throttleWait")} share={waitShare(metrics, metrics.throttleWaitMs)} />
            <ShareBar label={t("runDetail.backpressure")} share={waitShare(metrics, metrics.backpressuredMs)} />
          </div>
        ) : (
          <LoadingPanel className="min-h-24" />
        )}
      </Card>
      <BottleneckCard analysis={analysis} className="lg:col-span-2" />
    </div>
  );
}

/** A share of the running time of a task, as a whole percentage; – before it ran. */
export function share(part: number | undefined, running: number | undefined): string {
  if (!running) return "–";
  return `${Math.round(Math.min(1, Math.max(0, (part ?? 0) / running)) * 100)}%`;
}

function SubtasksCard({ metrics }: { metrics: RunMetrics | undefined }) {
  const t = useT();
  const language = usePreferences((s) => s.language);
  const subtasks = metrics?.subtasks ?? [];
  return (
    <Card title={t("runDetail.subtasks")}>
      <p className="mb-3 text-sm text-fg-muted">{t("runDetail.subtasksHint")}</p>
      <Table
        caption={t("runDetail.subtasks")}
        rows={subtasks}
        rowKey={(task, index) => `${task.vertex ?? ""}/${task.subtask ?? index}`}
        empty={t("runDetail.noSubtasks")}
        columns={[
          {
            key: "chain",
            header: t("runDetail.chain"),
            cell: (task) => <span className="font-mono">{task.vertex}</span>,
          },
          {
            key: "subtask",
            header: t("runDetail.subtask"),
            cell: (task) => `#${task.subtask ?? 0}`,
            className: "tabular-nums",
          },
          {
            key: "worker",
            header: t("runDetail.worker"),
            cell: (task) => <span className="font-mono text-xs">{task.worker}</span>,
          },
          {
            key: "in",
            header: t("runDetail.rowsIn"),
            cell: (task) => formatCount(task.rowsIn, language),
            align: "right",
            className: "tabular-nums",
          },
          {
            key: "out",
            header: t("runDetail.rowsOut"),
            cell: (task) => formatCount(task.rowsOut, language),
            align: "right",
            className: "tabular-nums",
          },
          {
            key: "busy",
            header: t("runDetail.busyShare"),
            cell: (task) =>
              share((task.runningMs ?? 0) - (task.idleMs ?? 0) - (task.backpressuredMs ?? 0), task.runningMs),
            align: "right",
            className: "tabular-nums",
          },
          {
            key: "idle",
            header: t("runDetail.idleShare"),
            cell: (task) => share(task.idleMs, task.runningMs),
            align: "right",
            className: "tabular-nums",
          },
          {
            key: "backpressured",
            header: t("runDetail.backpressuredShare"),
            cell: (task) => share(task.backpressuredMs, task.runningMs),
            align: "right",
            className: "tabular-nums",
          },
        ]}
      />
    </Card>
  );
}

function EdgesCard({ metrics }: { metrics: RunMetrics }) {
  const t = useT();
  const language = usePreferences((s) => s.language);
  return (
    <Card title={t("runDetail.edges")}>
      <p className="mb-3 text-sm text-fg-muted">{t("runDetail.edgesHint")}</p>
      <Table
        caption={t("runDetail.edges")}
        rows={metrics.edges ?? []}
        rowKey={(edge, index) => `${edge.source ?? ""}->${edge.target ?? index}`}
        columns={[
          {
            key: "edge",
            header: t("runDetail.edge"),
            cell: (edge) => <span className="font-mono">{`${edge.source} → ${edge.target}`}</span>,
          },
          {
            key: "local",
            header: t("runDetail.localBytes"),
            cell: (edge) => formatBytes(edge.localBytes, language),
            align: "right",
            className: "tabular-nums",
          },
          {
            key: "remote",
            header: t("runDetail.remoteBytes"),
            cell: (edge) => formatBytes(edge.remoteBytes, language),
            align: "right",
            className: "tabular-nums",
          },
          {
            key: "credit",
            header: t("runDetail.creditWait"),
            cell: (edge) => formatDuration(edge.creditWaitMs),
            align: "right",
            className: "tabular-nums",
          },
          {
            key: "queued",
            header: t("runDetail.queuedBuffers"),
            cell: (edge) => formatCount(edge.queuedBuffers, language),
            align: "right",
            className: "tabular-nums",
          },
        ]}
      />
    </Card>
  );
}

function Metrics({ id, live, metrics }: { id: string; live: boolean; metrics: RunMetrics | undefined }) {
  const t = useT();
  const language = usePreferences((s) => s.language);
  const history = useRunHistory(id, live);
  const samples = history.data ?? [];
  const { read, write } = rates(samples);
  const time = (ms: number) =>
    new Intl.DateTimeFormat(language, { hour: "2-digit", minute: "2-digit", second: "2-digit" }).format(ms);
  const count = (value: number) => new Intl.NumberFormat(language, { notation: "compact" }).format(value);
  const last = samples.at(-1);
  return (
    <div className="space-y-4">
      <Card title={t("runDetail.rates")}>
        <LineChart
          label={t("runDetail.rates")}
          summary={t("runDetail.ratesSummary", {
            read: formatCount(Math.round(read.at(-1)?.y ?? 0), language),
            write: formatCount(Math.round(write.at(-1)?.y ?? 0), language),
          })}
          series={[
            { id: "read", label: t("runDetail.read"), color: 1, points: read },
            { id: "write", label: t("runDetail.written"), color: 2, points: write },
          ]}
          formatY={count}
          formatX={time}
          empty={t("runDetail.noSamples")}
        />
      </Card>
      <Card title={t("runDetail.rowsChart")}>
        <LineChart
          label={t("runDetail.rowsChart")}
          summary={t("runDetail.rowsSummary", {
            read: formatCount(last?.rowsRead, language),
            written: formatCount(last?.rowsWritten, language),
          })}
          series={[
            {
              id: "read",
              label: t("runDetail.read"),
              color: 1,
              points: samples.map((s) => ({ x: Date.parse(s.at ?? ""), y: s.rowsRead ?? 0 })),
            },
            {
              id: "written",
              label: t("runDetail.written"),
              color: 2,
              points: samples.map((s) => ({ x: Date.parse(s.at ?? ""), y: s.rowsWritten ?? 0 })),
            },
          ]}
          formatY={count}
          formatX={time}
          empty={t("runDetail.noSamples")}
        />
      </Card>
      <SubtasksCard metrics={metrics} />
      {metrics?.edges && metrics.edges.length > 0 ? <EdgesCard metrics={metrics} /> : null}
      <Card title={t("runDetail.nodes")}>
        <Table
          caption={t("runDetail.nodes")}
          rows={metrics?.nodes ?? []}
          rowKey={(node, index) => node.node ?? String(index)}
          columns={[
            {
              key: "node",
              header: t("runDetail.node"),
              cell: (node) => <span className="font-mono">{node.node}</span>,
            },
            {
              key: "in",
              header: t("runDetail.rowsIn"),
              cell: (node) => formatCount(node.rowsIn, language),
              align: "right",
              className: "tabular-nums",
            },
            {
              key: "out",
              header: t("runDetail.rowsOut"),
              cell: (node) => formatCount(node.rowsOut, language),
              align: "right",
              className: "tabular-nums",
            },
          ]}
        />
      </Card>
    </div>
  );
}

/** A run: its facts, then its overview and metrics in tabs; the tab is in the address. */
export function RunDetailPage() {
  const t = useT();
  const language = usePreferences((s) => s.language);
  const { id = "" } = useParams();
  const [params, setParams] = useSearchParams();
  const requested = params.get("tab");
  const tab =
    requested === "metrics" ||
    requested === "plan" ||
    requested === "splits" ||
    requested === "tables" ||
    requested === "checkpoints" ||
    requested === "attempts" ||
    requested === "logs"
      ? requested
      : "overview";
  /** Keeps a choice of the current tab (a node, a task) in the address. */
  const choose = (key: "node" | "task" | "checkpoint" | "table", value: string) => {
    const changed = new URLSearchParams(params);
    changed.set(key, value);
    setParams(changed, { replace: true });
  };
  const detail = useRun(id);
  const run = detail.data?.run;
  const live = run ? !TERMINAL.includes(run.status as RunState) : true;
  const metrics = useRunMetrics(id, live);
  const analysis = useRunAnalysis(id, live);

  if (detail.isPending) {
    return <LoadingPanel className="min-h-64" />;
  }
  if (detail.isError || !run) {
    const missing = detail.error instanceof ApiError && detail.error.status === 404;
    return (
      <Card>
        <Empty
          icon="alert"
          title={
            missing
              ? t("runDetail.notFound", { id })
              : t("runDetail.failed", { message: (detail.error as Error | null)?.message ?? "" })
          }
        />
      </Card>
    );
  }
  return (
    <>
      <PageHeader
        title={run.job}
        description={
          <Link to="/runs" className="text-primary hover:underline">
            ← {t("runDetail.back")}
          </Link>
        }
        actions={
          <>
            <RunStateBadge state={run.status as RunState} />
            <RunControls run={run} />
          </>
        }
      />
      <Card className="mb-4">
        <DescriptionList
          items={[
            { label: t("runDetail.facts.id"), value: <span className="font-mono text-xs">{run.id}</span> },
            { label: t("runDetail.facts.submitted"), value: formatTime(run.submittedAt, language) },
            { label: t("runDetail.facts.started"), value: formatTime(run.startedAt, language) },
            { label: t("runDetail.facts.ended"), value: formatTime(run.endedAt, language) },
            { label: t("runDetail.facts.duration"), value: formatDuration(runDuration(run)) },
            ...(run.error
              ? [
                  {
                    label: t("runDetail.facts.error"),
                    value: (
                      <span>
                        <span className="font-mono text-xs text-danger">{run.error.code}</span> {run.error.message}
                      </span>
                    ),
                  },
                ]
              : []),
          ]}
        />
      </Card>
      <Tabs
        label={run.job ?? ""}
        value={tab}
        onChange={(next) => {
          const changed = new URLSearchParams(params);
          if (next === "overview") changed.delete("tab");
          else changed.set("tab", next);
          changed.delete("node");
          changed.delete("task");
          changed.delete("checkpoint");
          changed.delete("table");
          setParams(changed, { replace: true });
        }}
        tabs={[
          {
            id: "overview",
            label: t("runDetail.tabs.overview"),
            content: (
              <Overview
                live={live}
                metrics={metrics.data}
                analysis={analysis.isError ? undefined : (analysis.data as unknown as RunAnalysis | undefined)}
              />
            ),
          },
          {
            id: "metrics",
            label: t("runDetail.tabs.metrics"),
            content: <Metrics id={id} live={live} metrics={metrics.data} />,
          },
          {
            id: "plan",
            label: t("runDetail.tabs.plan"),
            content: (
              <PlanTab
                definition={detail.data?.definition}
                metrics={metrics.data}
                analysis={analysis.isError ? undefined : (analysis.data as unknown as RunAnalysis | undefined)}
                selected={params.get("node")}
                onSelect={(node) => choose("node", node)}
              />
            ),
          },
          {
            id: "splits",
            label: t("runDetail.tabs.splits"),
            content: <SplitsTab id={id} live={live} />,
          },
          {
            id: "tables",
            label: t("runDetail.tabs.tables"),
            content: (
              <TablesTab
                id={id}
                live={live}
                selected={params.get("table")}
                onSelect={(table) => choose("table", table)}
              />
            ),
          },
          {
            id: "checkpoints",
            label: t("runDetail.tabs.checkpoints"),
            content: (
              <CheckpointsTab
                id={id}
                live={live}
                running={run.status === "RUNNING"}
                selected={params.get("checkpoint")}
                onSelect={(checkpoint) => choose("checkpoint", checkpoint)}
              />
            ),
          },
          {
            id: "attempts",
            label: t("runDetail.tabs.attempts"),
            content: <AttemptsTab id={id} live={live} />,
          },
          {
            id: "logs",
            label: t("runDetail.tabs.logs"),
            content: (
              <LogsTab
                id={id}
                job={run.job ?? "run"}
                live={live}
                selected={params.get("task")}
                onSelect={(task) => choose("task", task)}
              />
            ),
          },
        ]}
      />
    </>
  );
}
