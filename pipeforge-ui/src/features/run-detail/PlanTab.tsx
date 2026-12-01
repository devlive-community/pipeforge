/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import type { NodeMetrics, RunMetrics } from "@pipeforge/client";
import { useMemo } from "react";
import { useRunPlan } from "@/api/queries";
import { readStructure, type StructureNode } from "@/features/job-editor/structure";
import { formatBytes, formatCount } from "@/features/runs/format";
import { useT } from "@/i18n";
import { usePreferences } from "@/state/preferences";
import { Badge, Button, Card, DagCanvas, DescriptionList, Empty, Table, type DagEdgeInfo, type DagNode } from "@/ui";
import { evidenceValue, type RunAnalysis } from "./analysis";
import { BottleneckCard } from "./Bottleneck";
import {
  backpressureShare,
  busyMs,
  chainIds,
  chainOf,
  linkOf,
  skewedTasks,
  tasksOf,
  type SubtaskMetrics,
} from "./chains";

/** The width of an edge for a rate: 1.5 for nothing, 8 for the fastest edge of the run. */
export function edgeWidthFor(rate: number | undefined, fastest: number): number | undefined {
  if (rate === undefined || fastest <= 0) return undefined;
  return 1.5 + 6.5 * Math.min(1, rate / fastest);
}

/**
 * The execution graph of a run with its counters and rates on it: each node shows the rows it
 * gave (a sink the rows it took) and its rate, edges are as thick as the rate on them, the
 * bottleneck is marked. Choosing a node shows its counters next to the graph.
 */
export function PlanTab({
  definition,
  metrics,
  analysis,
  selected,
  onSelect,
}: {
  definition: string | undefined;
  metrics: RunMetrics | undefined;
  analysis: RunAnalysis | undefined;
  selected: string | null;
  onSelect: (id: string) => void;
}) {
  const t = useT();
  const language = usePreferences((s) => s.language);
  const structure = useMemo(() => (definition ? readStructure(definition) : []), [definition]);
  const counters = new Map<string, NodeMetrics>((metrics?.nodes ?? []).map((n) => [n.node ?? "", n]));
  const rateOf = new Map((analysis?.rates ?? []).map((r) => [r.node, r]));
  const fastest = Math.max(0, ...(analysis?.rates ?? []).map((r) => r.rowsOutPerSecond));
  const bottleneck = analysis?.bottleneck.node ?? null;
  const compact = new Intl.NumberFormat(language, { notation: "compact", maximumFractionDigits: 1 });
  const plan = useRunPlan(definition);
  const partitions = new Map(
    (plan.data?.plan?.edges ?? []).map((e) => [
      `${e.from}->${e.to}`,
      { partition: e.partition, specified: e.specified },
    ]),
  );
  const networkEdge =
    analysis?.bottleneck.kind === "NETWORK"
      ? analysis.bottleneck.evidence.find((e) => e.metric === "remoteBytes" && e.target)
      : undefined;

  /** The label and tooltip of an edge: its partitioning, rate, bytes over the network and backpressure. */
  const edgeInfo = (from: string, to: string): DagEdgeInfo | undefined => {
    const link = linkOf(structure, metrics, from, to);
    const written = partitions.get(`${from}->${to}`);
    if (link.kind === "chained" || (link.kind === "unknown" && !written?.specified)) return undefined;
    const label = written?.partition ?? t("runDetail.plan.exchange");
    const parts = [
      written
        ? t(written.specified ? "runDetail.plan.partitionSpecified" : "runDetail.plan.partitionAuto", {
            partition: written.partition ?? "",
          })
        : t("runDetail.plan.exchange"),
    ];
    const rate = rateOf.get(from)?.rowsOutPerSecond;
    if (rate !== undefined) {
      parts.push(t("runDetail.perSecond", { rate: formatCount(Math.round(rate), language) }));
    }
    if (link.kind === "exchange") {
      if (link.edge) {
        parts.push(t("runDetail.plan.remote", { bytes: formatBytes(link.edge.remoteBytes, language) }));
      }
      const share = backpressureShare(tasksOf(metrics, link.source));
      if (share !== undefined) {
        parts.push(t("runDetail.plan.senderBackpressured", { share: `${Math.round(share * 100)}%` }));
      }
    }
    return {
      label,
      detail: parts.join(" · "),
      name: t("runDetail.plan.edgeName", { from, to, label }),
      emphasis:
        link.kind === "exchange" && networkEdge !== undefined
          ? networkEdge.node === link.source && networkEdge.target === to
          : false,
    };
  };

  if (structure.length === 0) {
    return (
      <Card>
        <Empty icon="topology" title={t("runDetail.plan.noDefinition")} />
      </Card>
    );
  }

  const nodes: DagNode[] = structure.map((node) => {
    const counter = counters.get(node.id);
    const rate = rateOf.get(node.id);
    const sink = node.kind === "sink";
    const rows = sink ? counter?.rowsIn : counter?.rowsOut;
    const perSecond = sink ? rate?.rowsInPerSecond : rate?.rowsOutPerSecond;
    const kind = t(`editor.kinds.${node.kind}`);
    const isBottleneck = node.id === bottleneck;
    return {
      id: node.id,
      kind: node.kind,
      detail: node.type,
      inputs: node.inputs,
      label: t(isBottleneck ? "runDetail.plan.nodeBottleneck" : "editor.nodeLabel", {
        id: node.id,
        kind,
        type: node.type,
      }),
      metric:
        rows === undefined
          ? undefined
          : t("runDetail.plan.nodeMetric", {
              rows: compact.format(rows),
              rate: compact.format(Math.round(perSecond ?? 0)),
            }),
      emphasis: isBottleneck,
      selected: node.id === selected,
    };
  });

  const chosen = structure.find((n) => n.id === selected);
  const counter = chosen ? counters.get(chosen.id) : undefined;
  const rate = chosen ? rateOf.get(chosen.id) : undefined;
  return (
    <div className="space-y-4">
      <Conclusion analysis={analysis} onSelect={onSelect} />
      <div className="grid items-start gap-4 lg:grid-cols-[minmax(0,2fr)_minmax(0,1fr)]">
        <Card flush className="overflow-hidden">
          <DagCanvas
            className="h-96"
            nodes={nodes}
            label={t("runDetail.plan.graph")}
            labels={{ zoomIn: t("editor.zoomIn"), zoomOut: t("editor.zoomOut"), fit: t("editor.fit") }}
            onSelect={onSelect}
            edgeWidth={(from) => edgeWidthFor(rateOf.get(from)?.rowsOutPerSecond, fastest)}
            edgeInfo={edgeInfo}
          />
        </Card>
        <Card title={chosen ? chosen.id : t("runDetail.plan.node")}>
          {chosen ? (
            <>
              <p className="mb-3 text-sm text-fg-muted">
                {t(`editor.kinds.${chosen.kind}`)} · <span className="font-mono">{chosen.type}</span>
              </p>
              {chosen.id === bottleneck ? (
                <p className="mb-3 rounded-control bg-warning-soft px-2 py-1 text-sm text-fg">
                  {t("runDetail.plan.isBottleneck")}
                </p>
              ) : null}
              <DescriptionList
                items={[
                  { label: t("runDetail.rowsIn"), value: formatCount(counter?.rowsIn, language) },
                  { label: t("runDetail.rowsOut"), value: formatCount(counter?.rowsOut, language) },
                  { label: t("runDetail.plan.filtered"), value: formatCount(counter?.rowsFiltered, language) },
                  { label: t("runDetail.plan.expanded"), value: formatCount(counter?.rowsExpanded, language) },
                  { label: t("runDetail.dirty"), value: formatCount(counter?.rowsDirty, language) },
                  { label: t("runDetail.plan.bytesIn"), value: formatBytes(counter?.bytesIn, language) },
                  { label: t("runDetail.plan.bytesOut"), value: formatBytes(counter?.bytesOut, language) },
                  {
                    label: t("runDetail.plan.rateIn"),
                    value: rate
                      ? t("runDetail.perSecond", { rate: formatCount(Math.round(rate.rowsInPerSecond), language) })
                      : "–",
                  },
                  {
                    label: t("runDetail.plan.rateOut"),
                    value: rate
                      ? t("runDetail.perSecond", { rate: formatCount(Math.round(rate.rowsOutPerSecond), language) })
                      : "–",
                  },
                ]}
              />
              {Object.keys(counter?.counters ?? {}).length > 0 ? (
                <section aria-label={t("runDetail.plan.pluginMetrics")} className="mt-4">
                  <h3 className="mb-2 text-sm font-medium text-fg">{t("runDetail.plan.pluginMetrics")}</h3>
                  <DescriptionList
                    items={Object.entries(counter?.counters ?? {}).map(([name, count]) => ({
                      label: <span className="font-mono">{name}</span>,
                      value: formatCount(count, language),
                    }))}
                  />
                </section>
              ) : null}
              <ChainTasks structure={structure} metrics={metrics} node={chosen.id} />
            </>
          ) : (
            <p className="text-sm text-fg-muted">{t("runDetail.plan.choose")}</p>
          )}
        </Card>
      </div>
      <BottleneckCard analysis={analysis} />
    </div>
  );
}

/** A skew or network bottleneck, said where it is, with a way to show it in the graph. */
function Conclusion({ analysis, onSelect }: { analysis: RunAnalysis | undefined; onSelect: (id: string) => void }) {
  const t = useT();
  const bottleneck = analysis?.bottleneck;
  if (!bottleneck?.node || (bottleneck.kind !== "SKEW" && bottleneck.kind !== "NETWORK")) return null;
  const node = bottleneck.node;
  let text: string;
  if (bottleneck.kind === "SKEW") {
    const task = bottleneck.evidence.find((e) => e.subtask !== null && e.subtask !== undefined);
    const factor = bottleneck.evidence.find((e) => e.metric === "skewFactor");
    text = t("runDetail.plan.skewConclusion", {
      chain: node,
      subtask: task?.subtask ?? "",
      factor: factor ? evidenceValue(factor.metric, factor.value) : "",
    });
  } else {
    const edge = bottleneck.evidence.find((e) => e.metric === "remoteBytes" && e.target);
    text = edge
      ? t("runDetail.plan.networkConclusion", { from: edge.node ?? node, to: edge.target ?? "" })
      : t("runDetail.kindHints.NETWORK");
  }
  return (
    <div className="flex flex-wrap items-center gap-3 rounded-card border border-warning bg-warning-soft px-4 py-3">
      <div className="min-w-0 flex-1">
        <p className="font-medium text-fg">{t(`runDetail.kinds.${bottleneck.kind}`)}</p>
        <p className="text-sm text-fg">{text}</p>
      </div>
      <Button variant="secondary" size="sm" onClick={() => onSelect(node)}>
        {t("runDetail.plan.showNode", { node })}
      </Button>
    </div>
  );
}

/** The tasks of the chain a node runs in: rows, busy and backpressured shares, skewed tasks marked. */
function ChainTasks({
  structure,
  metrics,
  node,
}: {
  structure: StructureNode[];
  metrics: RunMetrics | undefined;
  node: string;
}) {
  const t = useT();
  const language = usePreferences((s) => s.language);
  const chain = chainOf(structure, chainIds(metrics), node);
  if (!chain) return null;
  const tasks = tasksOf(metrics, chain);
  if (tasks.length === 0) return null;
  const skewed = skewedTasks(tasks);
  const share = (part: number, task: SubtaskMetrics) =>
    task.runningMs ? `${Math.round(Math.min(1, part / task.runningMs) * 100)}%` : "–";
  const caption = t("runDetail.plan.chainTasks", { chain });
  return (
    <div className="mt-4">
      <h3 className="mb-1 text-sm font-semibold text-fg">{caption}</h3>
      {skewed.size > 0 ? <p className="mb-2 text-xs text-fg-muted">{t("runDetail.plan.skewHint")}</p> : null}
      <Table
        caption={caption}
        rows={tasks}
        rowKey={(task, index) => String(task.subtask ?? index)}
        columns={[
          {
            key: "subtask",
            header: t("runDetail.subtask"),
            cell: (task) => (
              <span className="inline-flex items-center gap-1.5 tabular-nums">
                #{task.subtask ?? 0}
                {skewed.has(task.subtask ?? 0) ? <Badge tone="warning">{t("runDetail.plan.skewed")}</Badge> : null}
              </span>
            ),
          },
          {
            key: "worker",
            header: t("runDetail.worker"),
            cell: (task) => <span className="font-mono text-xs">{task.worker}</span>,
          },
          {
            key: "rows",
            header: t("runDetail.rowsIn"),
            cell: (task) => formatCount(task.rowsIn, language),
            align: "right",
            className: "tabular-nums",
          },
          {
            key: "busy",
            header: t("runDetail.busyShare"),
            cell: (task) => share(busyMs(task), task),
            align: "right",
            className: "tabular-nums",
          },
          {
            key: "backpressured",
            header: t("runDetail.backpressuredShare"),
            cell: (task) => share(task.backpressuredMs ?? 0, task),
            align: "right",
            className: "tabular-nums",
          },
        ]}
      />
    </div>
  );
}
