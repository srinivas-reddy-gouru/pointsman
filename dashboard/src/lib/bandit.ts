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
  /**
   * How much of alpha+beta came from an OFFLINE PRIOR (a warm start from bake-off data) rather
   * than from observed traffic. Without this an operator cannot tell "this arm is favoured
   * because we watched it work" from "this arm is favoured because someone seeded it", and those
   * warrant different actions. 0 for an arm nobody seeded, which is most of them.
   */
  seeded_observations: number;
  /** At least this much of the belief is your traffic (a floor; under the legacy ts1 semantics a weighted late
   *  signal counted as several observations). */
  live_observations: number;
  /** ts2 (17 Oct 2026): the discounted evidence the sampler draws from, alpha + beta - 2. */
  effective_mass?: number;
  /** ts2: terminal observations applied (one per decision attempt on this arm); null for a ts1 workload. */
  observed_decisions?: number | null;
  /** ts2: how many of those carry a rating now - a subset, never extra evidence; null for a ts1 workload. */
  rated_decisions?: number | null;
}

export interface Workload {
  sampling_key: string;
  tenant: string | null;
  task_type: string;
  /**
   * The reward composition this posterior was trained under ("additive" is the default shape).
   * Two workloads differing only in this field are two different BELIEFS about the same tenant
   * and task, and must never be read as one - which is why it rides the sampling key rather than
   * sitting in a config file this page would have to be trusted to have read.
   */
  reward_composition: string;
  /** "ts2" for every key this gateway writes; "ts1" for a frozen legacy key, never pooled with ts2. */
  learning_semantics?: "ts1" | "ts2";
  arms: ArmBelief[];
  arm_total?: number;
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

/** One member ARM of a cost-sampler state (16 Oct 2026; per provider and model since 17 Oct 2026). */
export interface CostMember {
  provider: string;
  model: string;
  /** decayed count the estimate rests on; 0 = the declared price alone */
  observations: number;
  /** the multiplier selection centres on: own observations shrunk toward the group's pooled multiplier (1.0 = as
   *  declared, day one); null for a free or unpriced model */
  cost_vs_declared: number | null;
  /** estimated share of calls that returned */
  completed: number;
  /** declared (a positive price), free (declared zero) or unknown (no price, never treated as free); null before priced */
  price: "declared" | "free" | "unknown" | null;
  /** 18 Oct 2026: updates applied since the sampler started, cumulative and never discounted (observations ages) */
  priced_updates?: number;
  reliability_updates?: number;
  failure_updates?: number;
}

/** One cost-sampler state: a lowest-cost bandit group of one tenant, or a quality profile with selection: cost. */
export interface CostScope {
  kind: "group" | "profile";
  tenant: string | null;
  name: string;
  /** the group's pooled multiplier: what a member with no evidence of its own is judged at (1.0 on day one) */
  prior_cost_vs_declared?: number;
  members: CostMember[];
}

/** GET /admin/bandit/cost-state: the gateway's in-memory cost learning, tenant-scoped server-side. */
export interface CostState {
  learn_from_direct: "off" | "observe" | null;
  page: number;
  size: number;
  total_items: number;
  scopes: CostScope[];
  /** 18 Oct 2026: the in-process sampler's identity; a new value is a restart, its counts begin again at zero */
  sampler_instance?: string | null;
}

export const bandit = {
  page: (page: number, size: number, search: string, org?: string) => api<BeliefState & { total: number }>(
    `/admin/bandit/state/page?${new URLSearchParams({ page: String(page), size: String(size), search, ...(org ? { org } : {}) })}`).then(p => ({ ...p, items: p.workloads })),
  arms: (key: string, page: number, size: number, search: string) => api<{ items: ArmBelief[]; total: number; arm_total: number; version: number }>(
    `/admin/bandit/state/arms?${new URLSearchParams({ sampling_key: key, page: String(page), size: String(size), search })}`),
  costState: (org?: string, page = 0, size = 25) => api<CostState>(`/admin/bandit/cost-state?page=${page}&size=${size}${org ? `&org=${org}` : ""}`),
  /** `org` is an ADMIN-only narrowing; ignored server-side for a non-ADMIN. */
  state: (org?: string) => api<BeliefState>(`/admin/bandit/state${org ? `?org=${org}` : ""}`),
};
