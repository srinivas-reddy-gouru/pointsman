import { api } from "@/lib/api";

/**
 * P6b — the belief-state client. Reads {@code GET /admin/bandit/state}: the router's CURRENT per-arm
 * Beta belief per workload, straight off the in-memory parameters registry. No table, no history —
 * a snapshot of the present. Role-scoping is the SERVER's job (the org prefix is server-injected for
 * a non-ADMIN); this client just addresses the view. snake_case, through api<T>().
 *
 * THREE distinct truths the UI must keep apart (never collapse into one "empty"):
 *   · enabled === false            → bandit routing is switched off; there is no learner at all.
 *   · enabled && !fetched          → the learner is on, but the registry has never been populated.
 *   · fetched && workloads empty   → live belief exists, just none in this scope.
 */

export interface ArmBelief {
  arm: string;
  alpha: number;
  beta: number;
  mean: number;
}

export interface Workload {
  sampling_key: string;
  tenant: string | null;
  task_type: string;
  arms: ArmBelief[];
}

export interface BeliefState {
  enabled: boolean;
  fetched: boolean;
  version: number | null;
  fetched_at: string | null;
  age_seconds: number | null;
  poll_interval_ms: number;
  workloads: Workload[];
  lints_key_count: number;
}

export const bandit = {
  /** `org` is an ADMIN-only narrowing; ignored server-side for a non-ADMIN. */
  state: (org?: string) => api<BeliefState>(`/admin/bandit/state${org ? `?org=${org}` : ""}`),
};
