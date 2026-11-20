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

/** cost (16 Oct 2026): a bandit group with objective: cost, sampled from observed cost per completed call. */
export type Provenance = "posterior" | "exploration_floor" | "uniform_prior" | "cost";

/** One arm's Beta belief at decision time (Thompson). LinTS rows self-describe differently. */
export interface PosteriorArm {
  arm: string;
  a?: number;
  b?: number;
}

/**
 * What the `posteriors` column actually turned out to be, once parsed.
 *
 * <p>`beta` carries per-arm Beta parameters and can be drawn. `lints` is a LinTS snapshot - a
 * linear model per arm (θ̂ and a Cholesky factor), which is NOT a Beta and must never be drawn as
 * one; only the arm names are recoverable, which is enough to say what happened without inventing
 * a curve. `null` is an honest absence.
 */
export type PosteriorSnapshot =
  | { kind: "beta"; arms: PosteriorArm[] }
  | { kind: "lints"; arms: string[] }
  | null;

/** Keys the LinTS snapshot uses for its own metadata rather than for an arm. */
const LINTS_META = new Set(["sampler", "v"]);

/**
 * Parses the raw `posteriors` JSON into something renderable.
 *
 * <p><b>Why this exists.</b> The field's TypeScript type used to claim `PosteriorArm[]` and its
 * comment claimed the server parsed it. Neither was true: `OpsDecisionQueryService` reads the
 * TEXT column with `parse()` and passes the JsonNode through verbatim, and `DecisionLogger` writes
 * an OBJECT keyed by arm id - `{"gpt-4o": {"alpha": 9.0, "beta": 3.0}}` for Thompson, and for
 * LinTS `{"sampler": "lints", "v": 12, "gpt-4o": {"theta": [...], "chol": [...]}}`. Calling
 * `.map()` on either threw a TypeError and took the whole Learning page down on any row click.
 * The unit tests passed throughout because their fixture hand-built the assumed array shape -
 * a fixture agreeing with the code about a wire neither had checked.
 *
 * <p>Accepts the array form too. Not for the server's sake - it never sends one - but because a
 * fixture and a future normalisation both reasonably might, and rejecting it would buy nothing.
 */
export function parsePosteriors(raw: unknown): PosteriorSnapshot {
  if (raw == null || typeof raw !== "object") return null;

  // The array form: already per-arm records.
  if (Array.isArray(raw)) {
    const arms = raw.filter((x): x is PosteriorArm =>
      !!x && typeof x === "object" && typeof (x as PosteriorArm).arm === "string");
    return arms.length ? { kind: "beta", arms } : null;
  }

  const obj = raw as Record<string, unknown>;

  // LinTS self-describes. Its per-arm values are linear-model snapshots, not Betas, so the arms
  // are named and nothing is drawn (the same ruling BeliefState applies to its LinTS keys).
  if (obj.sampler === "lints") {
    const arms = Object.keys(obj).filter((k) => !LINTS_META.has(k));
    return arms.length ? { kind: "lints", arms } : null;
  }

  // The Thompson form: {armId: {alpha, beta}}.
  const arms: PosteriorArm[] = [];
  for (const [arm, v] of Object.entries(obj)) {
    if (!v || typeof v !== "object") continue;
    const { alpha, beta } = v as { alpha?: unknown; beta?: unknown };
    if (typeof alpha === "number" && typeof beta === "number") {
      arms.push({ arm, a: alpha, b: beta });
    } else {
      arms.push({ arm });          // an arm we can name but not draw
    }
  }
  return arms.length ? { kind: "beta", arms } : null;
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
  /** RAW JSON from the decision_log column - the server does NOT reshape it. Read it through
   *  {@link parsePosteriors}, never by indexing or mapping directly. */
  posteriors: unknown;
  params_version: number | null;
  reward: number | null;                // null ⇒ PENDING (never a 0)
  latency_ms: number | null;
  cost_usd: number | null;
  feedback_score: number | null;        // the CALLER's rating as the gateway accepted it, not learner application
  /** V67 (18 Oct 2026): the revision and state of that feedback; both null for a row recorded before revisions were
   *  kept, or never rated. A withdrawal is "withdrawn" with a null score and its revision kept. */
  feedback_revision?: number | null;
  feedback_state?: "rated" | "withdrawn" | null;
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
  detail: (id:string)=>api<Decision>(`/admin/ops/decisions/entry?${new URLSearchParams({id})}`),
  list: (p: DecisionParams = {}) => api<DecisionPage>(`/admin/ops/decisions/page${qs(p)}`),
};

/** The posterior mean of a Beta(a,b). Re-exported from @/lib/beta (P6b lifted the belief math into
 *  one shared module); existing P6a imports keep working unchanged. */
export { betaMean } from "@/lib/beta";
