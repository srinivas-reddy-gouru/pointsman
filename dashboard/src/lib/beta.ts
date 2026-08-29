/**
 * The Beta-belief math shared by the two learning surfaces: P6a's single-arm curve (`BetaCurve`) and
 * P6b's overlaid per-workload distributions (`BetaOverlay`). Lifted here so both render the SAME
 * density from the SAME α/β the gateway ships — the server sends parameters, the browser draws them.
 */

/** The posterior mean of Beta(α,β) — the arm's currently believed reward rate. */
export function betaMean(a: number, b: number): number {
  return a + b > 0 ? a / (a + b) : 0.5;
}

/** The posterior standard deviation of Beta(α,β) — how *uncertain* that belief still is. */
export function betaSd(a: number, b: number): number {
  const n = a + b;
  if (n <= 0) return 0.5;
  return Math.sqrt((a * b) / (n * n * (n + 1)));
}

/**
 * How many recorded outcomes stand behind a Beta(a,b) belief.
 *
 * <p>The registry seeds every arm at Beta(1,1) — the flat prior that encodes "no information at
 * all" — so the evidence is `a + b - 2`, NOT `a + b`. Getting this wrong is the difference between
 * telling an operator an arm has two outcomes and telling them it has none, and the second is the
 * one that should stop them trusting the number.
 */
export function observations(a: number, b: number): number {
  return Math.max(0, Math.round(a + b - 2));
}

/**
 * Half-width of the roughly-95% credible band around the posterior mean: two posterior SDs.
 *
 * <p>This is the number that decides whether a visible gap between two arms is real. Two means far
 * apart, both with bands wider than the gap, is not a preference — it is two arms nobody has
 * watched for long enough. Rendering the mean without this is how a bandit surface lies politely.
 */
export function betaBand(a: number, b: number): number {
  return 2 * betaSd(a, b);
}

/**
 * Below this many outcomes an arm's band is wide enough to swallow the gap to its neighbours, so
 * its mean cannot separate it from the field. Not a property of this router — a property of
 * counting: at 30 outcomes a mean near 0.5 still carries a band of about ±0.18.
 */
export const THIN_EVIDENCE_BELOW = 30;

/**
 * Sample the (unnormalized) Beta density on an N-point grid over [0,1], returned with its own max so
 * a caller can scale each curve to its box. Endpoints are clamped off exactly 0/1 so the α<1 / β<1
 * singularities don't blow the curve up.
 */
export function betaDensity(a: number, b: number, n = 48): { ys: number[]; max: number } {
  const ys: number[] = [];
  let max = 0;
  for (let i = 0; i <= n; i++) {
    const x = Math.min(Math.max(i / n, 1e-4), 1 - 1e-4);
    const d = Math.pow(x, a - 1) * Math.pow(1 - x, b - 1);
    ys.push(d);
    if (d > max) max = d;
  }
  return { ys, max: max <= 0 ? 1 : max };
}

/** An SVG path for one density, scaled into a (w × h) box with the baseline at the bottom. */
export function betaPath(a: number, b: number, w: number, h: number, n = 48, top = 0): string {
  const { ys, max } = betaDensity(a, b, n);
  const pts: string[] = [];
  for (let j = 0; j <= n; j++) {
    const px = (j / n) * w;
    const py = h - (ys[j] / max) * (h - top - 2) - 1;
    pts.push(`${px.toFixed(1)},${py.toFixed(1)}`);
  }
  return "M" + pts.join(" L");
}

export type ConvergenceState = "converged" | "narrowing" | "exploring" | "single";

/**
 * How separated the leader's belief is from its closest rival — the honest reading of "has this
 * workload converged?". The prototype showed this chip with a hardcoded label; here it is DERIVED
 * from the actual α/β so it can never disagree with the curves the operator is looking at.
 *
 * The measure is a two-sample z-like separation of the posterior means, scaled by their combined
 * spread: `(μ₁ − μ₂) / √(σ₁² + σ₂²)`. That is deliberately uncertainty-aware — two means far apart
 * but both wildly uncertain (few observations) is NOT convergence, and this says so.
 *
 *   ≥ 2   converged      — the leader stands clear of the field
 *   ≥ 1   narrowing      — separating, not yet decided
 *   < 1   still exploring — the curves substantially overlap
 *
 * One arm ⇒ "single": there is nothing to separate from, so no convergence claim is made.
 */
export function convergence(arms: { alpha: number; beta: number }[]): {
  state: ConvergenceState;
  separation: number | null;
} {
  if (arms.length < 2) return { state: "single", separation: null };
  const ranked = [...arms].sort((p, q) => betaMean(q.alpha, q.beta) - betaMean(p.alpha, p.beta));
  const [first, second] = ranked;
  const spread = Math.sqrt(
    Math.pow(betaSd(first.alpha, first.beta), 2) + Math.pow(betaSd(second.alpha, second.beta), 2),
  );
  if (spread <= 0) return { state: "single", separation: null };
  const separation =
    (betaMean(first.alpha, first.beta) - betaMean(second.alpha, second.beta)) / spread;
  return {
    state: separation >= 2 ? "converged" : separation >= 1 ? "narrowing" : "exploring",
    separation,
  };
}
