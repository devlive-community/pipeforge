/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */

import { ApiError, type RunQuery } from "@pipeforge/client";
import { useQuery } from "@tanstack/react-query";
import { usePreferences } from "@/state/preferences";
import { api } from "./client";

/** Server and connector API versions. */
export function useVersion() {
  return useQuery({ queryKey: ["version"], queryFn: api.getVersion });
}

/** Installed plugins and the packages that could not be loaded. */
export function usePlugins() {
  return useQuery({ queryKey: ["plugins"], queryFn: api.listPlugins });
}

/** Built-in functions; the texts follow the UI language. */
export function useFunctions() {
  const language = usePreferences((s) => s.language);
  return useQuery({ queryKey: ["functions", language], queryFn: api.listFunctions });
}

/** Registered error codes; the texts follow the UI language. */
export function useErrorCodes() {
  const language = usePreferences((s) => s.language);
  return useQuery({ queryKey: ["errors", language], queryFn: api.listErrorCodes });
}

/** The JSON Schema of jobs with the options of the installed components; fetched once. */
/** How often the run pages ask again; TanStack Query skips the polls while the page is hidden. */
export const RUN_POLL_MS = 2000;

export function useRuns(query: RunQuery) {
  return useQuery({
    queryKey: ["runs", query],
    queryFn: () => api.listRuns(query),
    refetchInterval: RUN_POLL_MS,
    refetchIntervalInBackground: false,
    placeholderData: (previous) => previous,
  });
}

/** Retries a failed query once, but not an answer that the thing does not exist. */
function retryUnlessMissing(failures: number, error: unknown) {
  return failures < 1 && !(error instanceof ApiError && error.status === 404);
}

/** A run with its definition and transitions; asked again while `live`. */
export function useRun(id: string, live = true) {
  return useQuery({
    queryKey: ["run", id],
    queryFn: () => api.getRun(id),
    retry: retryUnlessMissing,
    refetchInterval: live ? RUN_POLL_MS : false,
  });
}

export function useRunMetrics(id: string, live: boolean) {
  return useQuery({
    queryKey: ["run-metrics", id],
    queryFn: () => api.getRunMetrics(id),
    refetchInterval: live ? RUN_POLL_MS : false,
  });
}

/** The plan of a run's definition, for the partitioning of its edges; nothing without a definition. */
export function useRunPlan(definition: string | undefined) {
  const language = usePreferences((s) => s.language);
  return useQuery({
    queryKey: ["run-plan", definition, language],
    queryFn: () => api.explainJob({ definition: definition ?? "" }),
    enabled: Boolean(definition),
    retry: false,
    staleTime: Infinity,
  });
}

export function useRunHistory(id: string, live: boolean) {
  return useQuery({
    queryKey: ["run-history", id],
    queryFn: () => api.getRunMetricsHistory(id),
    refetchInterval: live ? RUN_POLL_MS : false,
  });
}

/** The run analysis; a run whose analysis the server does not have answers 404, which is no error here. */
export function useRunAnalysis(id: string, live: boolean) {
  return useQuery({
    queryKey: ["run-analysis", id],
    queryFn: () => api.getRunAnalysis(id),
    retry: retryUnlessMissing,
    refetchInterval: live ? RUN_POLL_MS : false,
  });
}

export function useRunSplits(id: string, live: boolean) {
  return useQuery({
    queryKey: ["run-splits", id],
    queryFn: () => api.listRunSplits(id),
    refetchInterval: live ? RUN_POLL_MS : false,
  });
}

/** The tables of a run with their state, rows, rate and last error; asked again while it runs. */
export function useRunTables(id: string, live: boolean) {
  return useQuery({
    queryKey: ["run-tables", id],
    queryFn: () => api.listRunTables(id),
    refetchInterval: live ? RUN_POLL_MS : false,
  });
}

/** The schemas the run registered for its tables; they do not change while it runs. */
export function useRunSchemas(id: string) {
  return useQuery({
    queryKey: ["run-schemas", id],
    queryFn: () => api.listRunSchemas(id),
  });
}

export function useRunTasks(id: string, live: boolean) {
  return useQuery({
    queryKey: ["run-tasks", id],
    queryFn: () => api.listRunTasks(id),
    refetchInterval: live ? RUN_POLL_MS : false,
  });
}

/** The checkpoints and savepoints of a run, newest first; asked again while it runs. */
export function useRunCheckpoints(id: string, live: boolean) {
  return useQuery({
    queryKey: ["run-checkpoints", id],
    queryFn: () => api.listRunCheckpoints(id),
    refetchInterval: live ? RUN_POLL_MS : false,
  });
}

/** The attempts of a run, oldest first; asked again while it has not ended. */
export function useRunAttempts(id: string, live: boolean, enabled = true) {
  return useQuery({
    queryKey: ["run-attempts", id],
    enabled,
    queryFn: () => api.listRunAttempts(id),
    refetchInterval: live ? RUN_POLL_MS : false,
  });
}

/** The master, the workers and their slots; asked again like the run pages. */
/** PF-CLUS-0015: the server was started without a master, which only a restart changes. */
export function noMaster(error: unknown): boolean {
  return error instanceof ApiError && error.code === "PF-CLUS-0015";
}

/** The cluster, followed while the page is open; not asked again from a server without a master. */
export function useCluster() {
  return useQuery({
    queryKey: ["cluster"],
    queryFn: () => api.getCluster(),
    refetchInterval: (query) => (noMaster(query.state.error) ? false : RUN_POLL_MS),
    placeholderData: (previous) => previous,
  });
}

export function useJobSchema() {
  return useQuery({ queryKey: ["job-schema"], queryFn: api.getJobSchema, staleTime: Infinity });
}

/** The options of one component; only fetched once a component is chosen. */
export function useComponent(
  type: "source" | "transform" | "sink" | undefined,
  identifier: string | undefined,
  plugin?: string,
) {
  return useQuery({
    queryKey: ["component", type, identifier, plugin],
    queryFn: () => api.getComponent(type as "source", identifier as string, plugin),
    enabled: Boolean(type && identifier),
  });
}

/**
 * Whether the server has a master to run jobs on, asked once: false only when it answers that it
 * has none (PF-CLUS-0015); true while the answer is pending or for any other answer, since a
 * master that cannot be reached now may answer when a run is submitted.
 */
export function useHasMaster(): boolean {
  const check = useQuery({
    queryKey: ["has-master"],
    queryFn: () => api.getCluster(),
    retry: false,
    staleTime: Infinity,
    refetchOnWindowFocus: false,
  });
  return !noMaster(check.error);
}
