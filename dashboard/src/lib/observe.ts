import { api } from "@/lib/api";

/**
 * The observe read plane (P4a): /admin/observe/requests — SERVED requests from the usage
 * LEDGER (successes and terminal failures; unattributable pre-auth failures live in metrics/logs). Every field is real, recorded at serve time.
 * Tenant scoping is server-side (ADMIN any org; TENANT_ADMIN/VIEWER locked to their own).
 */

export interface LedgerRequest {
  id: number;
  request_id?: string | null;
  org_id: string;
  app_id: string | null;
  user_id: string | null;
  api_key_id: string | null;
  model: string | null;          // null on failures that never resolved a model
  provider: string | null;
  prompt_tokens: number;
  completion_tokens: number;
  total_tokens: number;
  cost_usd: number;
  cache_hit: boolean;
  /** Null when tracing was off for that request — show the honest state, never a dead link. */
  trace_id: string | null;
  created_at: string;
  /** Phase A: the HTTP status the client received (>=400 = failure); null only on pre-V14 rows. */
  status: number | null;
  /** The error grammar the client saw (envelope code → type). Null on successes. */
  error_type: string | null;
  /** Receipt → response committed. Null on pre-V14 rows — never invented. */
  latency_ms: number | null;
}

export interface DispatchPage { request_id:string|null; correlation_available:boolean; recording_enabled:boolean; page:number; has_next:boolean; items:{dispatch_id:string;sequence:number;rung:number;attempt:number;provider:string;model:string;outcome:string;http_status:number|null;error_class:string|null;cost_usd:number|null;usage_provenance:string;dispatched_at:string;finished_at:string|null}[] }

export interface RequestPage {
  items: LedgerRequest[];
  page: number;
  size: number;
  total_items: number;
  total_pages: number;
}

export interface RequestFilters {
  from?: string;
  to?: string;
  model?: string;
  cache_hit?: boolean;
  /** Phase A: success (status < 400) | failure (status >= 400). */
  outcome?: "success" | "failure";
  page?: number;
  size?: number;
}

export const observe = {
  requests: (orgId: string, filters: RequestFilters = {}) => {
    const q = new URLSearchParams({ org: orgId });
    if (filters.from) q.set("from", filters.from);
    if (filters.to) q.set("to", filters.to);
    if (filters.model) q.set("model", filters.model);
    if (filters.cache_hit !== undefined) q.set("cache_hit", String(filters.cache_hit));
    if (filters.outcome) q.set("outcome", filters.outcome);
    if (filters.page !== undefined) q.set("page", String(filters.page));
    if (filters.size !== undefined) q.set("size", String(filters.size));
    return api<RequestPage>(`/admin/observe/requests?${q}`);
  },
  dispatches: (id:number,page:number) => api<DispatchPage>(`/admin/observe/requests/${id}/dispatches?page=${page}&size=25`),
  request: (id: number) => api<LedgerRequest>(`/admin/observe/requests/${id}`),
};

/* ── P4b: the shaped metrics overview (ADMIN-only-global — see the controller's ruling) ── */

export interface MetricPoint { t: number; v: number }

export interface Overview {
  available: boolean;
  reason: string | null;
  window_minutes: number;
  request_rate_per_min: MetricPoint[] | null;
  latency_ms: { p50: MetricPoint[]; p95: MetricPoint[]; p99: MetricPoint[] } | null;
  error_rate_pct: MetricPoint[] | null;
  cache: { hit_rate_pct: number | null; hits: number; misses: number; cost_saved_usd: number | null } | null;
  spend: { window_usd: number; by_model: { model: string; usd: number }[] } | null;
  bandit: { decisions: number; rewards_delivered: number; params_age_seconds: number | null } | null;
}

export const observeMetrics = {
  overview: () => api<Overview>("/admin/observe/metrics/overview"),
};

/* ── Phase B: ledger analytics (org-scoped — every role sees their own org) ── */

export type AnalyticsWindow = "24h" | "7d" | "30d";

export interface AnalyticsPoint {
  t: number; requests: number; failures: number; spend: number; tokens: number;
  /** success-only split for the stacked tokens panel */
  prompt_tokens?: number;
  completion_tokens?: number;
  /** null = no measured latency in the bucket (pre-V14) — a gap, never 0. */
  mean_latency_ms?: number | null;
  p50_latency_ms?: number | null;
  p95_latency_ms?: number | null;
}

export interface AnalyticsTotals {
  requests: number; failures: number; success_rate_pct: number | null;
  spend: number; tokens: number;
  mean_latency_ms: number | null; p95_latency_ms: number | null;
}

export interface AnalyticsOverview {
  window_hours: number;
  bucket_unit: string;
  series: AnalyticsPoint[];
  totals: AnalyticsTotals;
  /** B.1: the same-length window immediately before — null when it had no traffic (no delta). */
  prior_totals: AnalyticsTotals | null;
}

export interface GroupRow {
  value: string | null;
  requests: number; failures: number; success_rate_pct: number | null;
  prompt_tokens: number; completion_tokens: number; cost: number;
  avg_tokens: number | null; mean_latency_ms: number | null; p95_latency_ms: number | null;
  last_seen: string;
  /** B.1: per-group request trend, [epochSec, count] pairs — the inline sparkline. */
  spark: [number, number][];
}

export interface CacheAnalytics {
  hits: number; misses: number; hit_rate_pct: number | null;
  hit_mean_latency_ms: number | null; miss_mean_latency_ms: number | null;
  series: { t: number; hits: number; misses: number }[];
  /** An ESTIMATE (hit tokens × CURRENT registry prices) — always render labeled. */
  saved_estimate_usd: number;
}

export interface ErrorsAnalytics {
  series: AnalyticsPoint[];
  by_type: { key: string; count: number }[];
  by_status: { key: string; count: number }[];
  by_model: { key: string; count: number }[];
}

const win = (orgId: string, window: AnalyticsWindow) =>
  new URLSearchParams({ org: orgId, window });

export const analytics = {
  overview: (orgId: string, window: AnalyticsWindow) =>
    api<AnalyticsOverview>(`/admin/observe/analytics/overview?${win(orgId, window)}`),
  groupBy: (orgId: string, window: AnalyticsWindow, dimension: "model" | "provider" | "key") =>
    api<GroupRow[]>(`/admin/observe/analytics/groupby?${win(orgId, window)}&dimension=${dimension}`),
  cache: (orgId: string, window: AnalyticsWindow) =>
    api<CacheAnalytics>(`/admin/observe/analytics/cache?${win(orgId, window)}`),
  errors: (orgId: string, window: AnalyticsWindow) =>
    api<ErrorsAnalytics>(`/admin/observe/analytics/errors?${win(orgId, window)}`),
};
