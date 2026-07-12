import { api } from "@/lib/api";

/**
 * The observe read plane (P4a): /admin/observe/requests — SERVED requests from the usage
 * LEDGER (one row per billable request; failures and rate-limit rejections produce no ledger
 * row and live in metrics/traces — P4b/P4c). Every field is real, recorded at serve time.
 * Tenant scoping is server-side (ADMIN any org; TENANT_ADMIN/VIEWER locked to their own).
 */

export interface LedgerRequest {
  id: number;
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
