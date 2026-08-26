import { api } from "@/lib/api";
import type { PageData } from "@/components/hierarchy/PaginatedTable";

/**
 * P6a — the decision-feed client. Reads {@code GET /admin/ops/decisions}: one routing decision per row
 * from the propensity log, newest first, filtered by the residual predicates (provenance / task / algorithm).
 * The response is the shared page envelope ({items, page, size, total_items, total_pages}) plus a page-level
 * {@code disclosures} block (sample rate + drop count) — so the PaginatedTable consumes it like every other
 * list, and the header can surface the honesty banners. Role-scoping is the SERVER's job (the org filter is
 * server-injected for a non-ADMIN); this client just addresses the view. snake_case, through api<T>().
 *
 * The honesty contract mirrors the wire (never softened here):
 *   · reward == null  ⇒ PENDING — the outcome has not landed. NEVER rendered as a 0.
 *   · reward === 0 with reward_at set ⇒ a genuine SETTLED FAILURE (the error_penalty short-circuit).
 *   · posteriors / reward_components / candidates absent ⇒ the blob was missing or unparseable server-side;
 *     the UI shows an honest absence, never a fabricated belief.
 */

export type Provenance = "posterior" | "exploration_floor" | "uniform_prior";

/** One arm's Beta belief at decision time (Thompson). LinTS rows self-describe differently — P6b. */
export interface PosteriorArm {
  arm: string;
  a?: number;
  b?: number;
}

export interface Decision {
  decision_id: string;
  ts: string;
  tenant: string | null;
  task_type: string | null;
  strategy: string;
  provenance: Provenance | null;
  action: string;                       // the chosen arm (the sampler's pick)
  served_arm: string | null;            // the arm that actually served; differs from action when
                                        // a rule elimination or failure re-routed; null = no reward yet
  candidates: unknown;                  // raw JSON (candidate list); shape varies — treated opaquely
  candidate_count: number | null;
  propensity: number | null;
  posteriors: PosteriorArm[] | null;    // parsed server-side; null = absent/unparseable
  params_version: number | null;
  reward: number | null;                // null ⇒ PENDING (never a 0)
  latency_ms: number | null;
  cost_usd: number | null;
  feedback_score: number | null;
  reward_at: string | null;             // null ⇒ pending discriminator
  reward_components: Record<string, number> | null;
  weights: Record<string, number> | null;   // active weights for this row's tenant (settled rows only)
}

export interface Disclosures {
  sample_rate: number;                  // < 1.0 ⇒ the table is a sample; counts are estimates
  dropped_total: number;                // bounded-writer drops, CUMULATIVE SINCE BOOT (no window)
}

export interface DecisionPage extends PageData<Decision> {
  disclosures: Disclosures;
}

export interface DecisionParams {
  provenance?: Provenance;
  task_type?: string;
  strategy?: "bandit" | "lints";
  /** ADMIN-only narrowing; ignored server-side for a non-ADMIN (their org is server-injected). */
  org?: string;
  page?: number;
  size?: number;
}

function qs(p: DecisionParams): string {
  const q = new URLSearchParams();
  if (p.provenance) q.set("provenance", p.provenance);
  if (p.task_type && p.task_type.trim()) q.set("task_type", p.task_type.trim());
  if (p.strategy) q.set("strategy", p.strategy);
  if (p.org) q.set("org", p.org);
  if (p.page !== undefined) q.set("page", String(p.page));
  if (p.size !== undefined) q.set("size", String(p.size));
  const s = q.toString();
  return s ? `?${s}` : "";
}

export const decisions = {
  list: (p: DecisionParams = {}) => api<DecisionPage>(`/admin/ops/decisions${qs(p)}`),
};

/** The posterior mean of a Beta(a,b). Re-exported from @/lib/beta (P6b lifted the belief math into
 *  one shared module); existing P6a imports keep working unchanged. */
export { betaMean } from "@/lib/beta";
