import { api } from "@/lib/api";
import type { PageData } from "@/components/hierarchy/PaginatedTable";
import type { Key } from "@/lib/keys";

/**
 * Slice 1a — the hierarchy drill client (Organizations → Apps → Keys). Every list is server-side:
 * page/size/search/sort ride the query string, the response is the one shared page shape
 * ({items, page, size, total_items, total_pages}) — identical to /admin/observe/requests, so the
 * PaginatedTable consumes every level the same way. snake_case, through api<T>() like the rest.
 *
 * Role-scoped roots are the SERVER's job (every endpoint carries the org/membership SpEL gate);
 * this client just addresses the level. A TENANT_ADMIN calling another org's apps gets a 403.
 */

export interface ListParams {
  page?: number;
  size?: number;
  search?: string;
  /** Wire sort: "created_at" (asc) / "-created_at" (desc) / "name" / "". */
  sort?: string;
}

export type OrgStatus = "ACTIVE" | "SUSPENDED";

/** The four nodes a limit can hang off — the drill spine. */
export type LimitLevel = "org" | "app" | "user" | "key";

/** Slice 2b — one metric's server-resolved picture. The column and the editor read THIS; the client
 *  never recomputes a min (M-EFFECTIVE-FROM-SERVER / M-CAP-FROM-SERVER). {@code ceiling == null} → no cap. */
export interface MetricView {
  set: number | null;
  effective: number | null;
  ceiling: number | null;
  ceiling_source: string | null;   // "app" | "org" | "user" | "global" | null
}

export interface EffectiveLimits {
  rpm: MetricView;
  tpm: MetricView;
  budget_usd: MetricView;
  concurrency: MetricView;
  /** The scope's OWN budget rule's window (post-flip every budget rides its own calendar
   *  window, monthly by the writer's default); absent/null when no budget is set. */
  budget_window?: "DAILY" | "WEEKLY" | "MONTHLY" | null;
}

/** Slice 3c — the rollup's as-of-consistent spend triple for one row. {@code null} on a row = no rollup row
 *  this window (the cell's honest-$0 / unknown branch); {@code effective_usd == null} = uncapped at as_of. */
export interface RollupView {
  spend_usd: number;
  effective_usd: number | null;
  utilization: number | null;
}

/** The PUT body for a limit write (blank field = inherit). budget_window is NOT part of the body —
 *  the API rejects it (V21: the engine window is global; the stored column is reserved, untouched). */
export interface NodeLimits {
  rpm_limit: number | null;
  tpm_limit: number | null;
  max_budget: number | null;
  concurrency_limit: number | null;
}

const EFFECTIVE_PATH: Record<LimitLevel, (id: string) => string> = {
  org: (id) => `/admin/organizations/${id}/effective-limits`,
  app: (id) => `/admin/apps/${id}/effective-limits`,
  user: (id) => `/admin/users/${id}/effective-limits`,
  key: (id) => `/admin/keys/${id}/effective-limits`,
};
const LIMITS_PATH: Record<LimitLevel, (id: string) => string> = {
  org: (id) => `/admin/organizations/${id}/limits`,
  app: (id) => `/admin/apps/${id}/limits`,
  user: (id) => `/admin/users/${id}/limits`,
  key: (id) => `/admin/keys/${id}/limits`,
};

/** Roster row — carries batched per-page child counts (users_count went live in Slice 1b). */
export interface OrgRow {
  id: string;
  name: string;
  status: OrgStatus;
  created_at: string;
  apps_count: number | null;
  keys_count: number | null;
  users_count: number | null;
  // the full limit truth rides along (view-only; Slice 2 edits it)
  max_budget: number | null;
  rpm_limit: number | null;
  tpm_limit: number | null;
  concurrency_limit: number | null;
  budget_window: string | null;
  // Slice 2b — server-resolved set/effective per metric (roster rows only). The column reads this.
  effective_limits: EffectiveLimits | null;
  // Slice 3c — the rollup spend triple (null = no rollup row this window). The bar reads this.
  rollup?: RollupView | null;
}

export interface AppRow {
  id: string;
  org_id: string;
  name: string;
  status: OrgStatus;
  created_at: string;
  keys_count: number | null;
  users_count: number | null;   // Slice 1b: live
  max_budget: number | null;
  budget_window: string | null;               // Slice 2b: carried so the editor preserves it on save
  effective_limits: EffectiveLimits | null;   // Slice 2b
  rollup?: RollupView | null;                  // Slice 3c
}

/** Slice 1b — a limit-bearing hierarchy user (NOT an admin-account login). */
export interface UserRow {
  id: string;
  org_id: string | null;
  app_id: string | null;
  email: string | null;
  status: OrgStatus;
  created_at: string;
  keys_count: number | null;
  // view-only limit context (Slice 2 edits it)
  rpm_limit: number | null;
  tpm_limit: number | null;
  max_budget: number | null;
  concurrency_limit: number | null;
  budget_window: string | null;
  effective_limits: EffectiveLimits | null;   // Slice 2b (app-scoped users list only)
  rollup?: RollupView | null;                  // Slice 3c
}

function qs(p: ListParams): string {
  const q = new URLSearchParams();
  if (p.page !== undefined) q.set("page", String(p.page));
  if (p.size !== undefined) q.set("size", String(p.size));
  if (p.search && p.search.trim()) q.set("search", p.search.trim());
  if (p.sort) q.set("sort", p.sort);
  const s = q.toString();
  return s ? `?${s}` : "";
}

export const hierarchy = {
  // ── Organizations (roster — ADMIN only server-side) ──
  orgs: (p: ListParams = {}) => api<PageData<OrgRow>>(`/admin/organizations${qs(p)}`),
  org: (orgId: string) => api<OrgRow>(`/admin/organizations/${orgId}`),

  // ── Apps under an org (ADMIN or own-org TENANT_ADMIN/VIEWER) ──
  apps: (orgId: string, p: ListParams = {}) =>
    api<PageData<AppRow>>(`/admin/organizations/${orgId}/apps${qs(p)}`),
  app: (appId: string) => api<AppRow>(`/admin/apps/${appId}`),
  createApp: (orgId: string, name: string) =>
    api<AppRow>(`/admin/organizations/${orgId}/apps`, { method: "POST", body: { name } }),

  // ── Users under a parent (Slice 1b — the tier between Apps and Keys) ──
  usersByApp: (appId: string, p: ListParams = {}) =>
    api<PageData<UserRow>>(`/admin/apps/${appId}/users${qs(p)}`),
  usersByOrg: (orgId: string, p: ListParams = {}) =>
    api<PageData<UserRow>>(`/admin/organizations/${orgId}/users${qs(p)}`),
  user: (userId: string) => api<UserRow>(`/admin/users/${userId}`),
  createUser: (appId: string, email: string) =>
    api<UserRow>(`/admin/apps/${appId}/users`, { method: "POST", body: { email } }),

  // ── Keys under a parent (the drill leaf) — standalone under an app OR attributed to a user ──
  keysByApp: (appId: string, p: ListParams = {}) =>
    api<PageData<Key>>(`/admin/apps/${appId}/keys${qs(p)}`),
  keysByUser: (userId: string, p: ListParams = {}) =>
    api<PageData<Key>>(`/admin/users/${userId}/keys${qs(p)}`),

  // ── Slice 2b — limits: the node's set/effective/ceiling per metric, and the restrict-only write.
  //    The editor prefills + caps from effectiveLimits (one source); updateLimits hits the clamp.
  effectiveLimits: (level: LimitLevel, id: string) => api<EffectiveLimits>(EFFECTIVE_PATH[level](id)),
  updateLimits: (level: Exclude<LimitLevel, "org">, id: string, body: NodeLimits) =>
    api<unknown>(LIMITS_PATH[level](id), { method: "PUT", body }),
};
