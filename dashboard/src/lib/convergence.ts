import { api } from "@/lib/api";

/**
 * P6c — the convergence client + the derived rules the page renders from. Reads
 * {@code GET /admin/ops/convergence}: decision_log bucket-aggregated per (task_type, arm, bucket),
 * ON-DEMAND (probe-proven — no rollup). Role-scoping is the SERVER's job; granularity is
 * server-computed from the range (the client sends only days).
 *
 * The honesty contract, mirrored not softened:
 *   · mean_reward is over SETTLED rows only; null ⇔ zero settled rows in the bucket. The pending
 *     count travels beside it so a mean is never read against a silent partial denominator.
 *   · Everything here is an estimate while disclosures.sample_rate < 1 — the page says so.
 *   · NO regret exists anywhere (Ruling E): share-shift is an observation ("the router increasingly
 *     routes X"), never a verdict that X was best — that would need a counterfactual this data
 *     doesn't hold.
 */

export interface ConvergenceBucket {
  bucket: string;
  task_type: string;
  arm: string;
  decisions: number;
  settled: number;
  pending: number;
  mean_reward: number | null;   // null ⇔ zero settled rows — never a fabricated number
  exploit: number;
  explore: number;
  cold_start: number;
}

export interface ConvergenceResponse {
  range_days: number;
  granularity: "hour" | "day";
  items: ConvergenceBucket[];
  disclosures: { sample_rate: number; dropped_total: number };
}

export const convergence = {
  page: (days: number, page: number, size: number, search: string, task = "") => api<ConvergenceResponse & { total: number }>(
    `/admin/ops/convergence/page?${new URLSearchParams({ days: String(days), page: String(page), size: String(size), search, task_type: task })}`),
  /** `org` is ADMIN-only narrowing; ignored server-side for a non-ADMIN. */
  get: (days: number, org?: string) =>
    api<ConvergenceResponse>(`/admin/ops/convergence?days=${days}${org ? `&org=${org}` : ""}`),
};

// ── the derived rules (P6b's convergence-chip precedent: derived, not decorative, rule visible) ──

/**
 * Normalized share entropy over one bucket's arm shares: 1.0 = traffic evenly split across arms,
 * 0 = one arm takes everything. The prototype's chart-caption number.
 */
export function shareEntropy(shares: number[]): number {
  const live = shares.filter((s) => s > 1e-9);
  if (live.length <= 1) return 0;
  const h = -live.reduce((acc, p) => acc + p * Math.log(p), 0);
  return h / Math.log(shares.length);
}

export type ShareConvergence = "converged" | "narrowing" | "exploring";

/** The thresholds, exported so the chip's tooltip can SHOW the rule rather than assert a vibe. */
export const CONVERGED_BELOW = 0.55;
export const NARROWING_DROP = 0.1;

/**
 * The workload's convergence state from its share-entropy trajectory (first → last bucket):
 *   · entropy now below {@link CONVERGED_BELOW}                    → converged
 *   · entropy has fallen by at least {@link NARROWING_DROP}        → narrowing
 *   · otherwise                                                    → still exploring
 * Falling entropy IS the trend the share chart shows — this only names it, on a visible rule.
 */
export function shareConvergence(entropyFirst: number, entropyLast: number): ShareConvergence {
  if (entropyLast < CONVERGED_BELOW) return "converged";
  if (entropyFirst - entropyLast >= NARROWING_DROP) return "narrowing";
  return "exploring";
}

/** Pending share above this ⇒ the bucket is still SETTLING: its mean sits on a small denominator. */
export const SETTLING_ABOVE = 0.25;

export function isSettling(pending: number, decisions: number): boolean {
  return decisions > 0 && pending / decisions > SETTLING_ABOVE;
}
