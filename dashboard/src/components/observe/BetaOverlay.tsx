import { betaBand, betaDensity, betaMean, observations, THIN_EVIDENCE_BELOW } from "@/lib/beta";
import type { ArmBelief } from "@/lib/bandit";

/**
 * P6b - the per-workload belief overlay: every arm's Beta density drawn on ONE shared [0,1] axis, so
 * the comparison is direct. Separation of the curves is convergence; overlap is ongoing exploration.
 * The leader (highest posterior mean) is emphasized and filled; each arm's mean is ticked on the axis.
 *
 * <p>Unlike P6a's single-arm {@code BetaCurve} — where each curve is normalized to its own box —
 * these curves share one vertical scale, because a taller (more certain) curve carries real meaning
 * against its neighbours. The density math itself is the shared {@code @/lib/beta} helper.
 */

/** A stable per-arm hue: index-assigned from a fixed ramp, so an arm keeps its colour within a card. */
const RAMP = ["var(--color-primary)", "#7c4dcc", "#0e8060", "#c2571f", "#2563c9", "#a1791f"];

export function BetaOverlay({ arms, label }: { arms: ArmBelief[]; label: string }) {
  const W = 680;
  const H = 170;
  const padL = 10;
  const padR = 10;
  const top = 16;
  const base = 126;
  const plotW = W - padL - padR;
  const N = 64;

  const ranked = [...arms].sort((p, q) => q.mean - p.mean);
  const leader = ranked[0]?.arm;

  // ONE vertical scale across every arm — a more certain (taller) belief must read as taller here.
  const densities = arms.map((a) => ({ arm: a, d: betaDensity(a.alpha, a.beta, N) }));
  const sharedMax = Math.max(...densities.map((x) => x.d.max), 1e-9);

  return (
    <svg width="100%" viewBox={`0 0 ${W} ${H}`} role="img"
      aria-label={`Overlaid belief distributions for ${label}`} className="block">
      {/* axis + gridlines */}
      <line x1={padL} y1={base} x2={W - padR} y2={base} stroke="var(--color-hairline)" strokeWidth={1} />
      {[0, 0.25, 0.5, 0.75, 1].map((t) => {
        const x = padL + t * plotW;
        return (
          <g key={t}>
            <line x1={x} y1={top} x2={x} y2={base} stroke="var(--color-hairline)" strokeWidth={1} opacity={0.6} />
            <text x={x} y={base + 16} textAnchor="middle" fontSize={10} fill="var(--color-ink-faint)"
              className="font-data">{t.toFixed(2)}</text>
          </g>
        );
      })}
      <text x={padL + plotW / 2} y={H - 4} textAnchor="middle" fontSize={10} fill="var(--color-ink-faint)">
        believed reward: 0 = every call scored badly, 1 = every call scored well
      </text>

      {densities.map(({ arm, d }, i) => {
        const isLeader = arm.arm === leader;
        const col = colorFor(arms, arm.arm, i);
        const pts: string[] = [];
        for (let j = 0; j <= N; j++) {
          const px = padL + (j / N) * plotW;
          const py = base - (d.ys[j] / sharedMax) * (base - top);
          pts.push(`${px.toFixed(1)},${py.toFixed(1)}`);
        }
        const path = "M" + pts.join(" L");
        const mx = padL + betaMean(arm.alpha, arm.beta) * plotW;
        return (
          <g key={arm.arm}>
            {isLeader && (
              <path d={`${path} L${W - padR},${base} L${padL},${base} Z`} fill={col} opacity={0.1} />
            )}
            <path d={path} fill="none" stroke={col} strokeWidth={isLeader ? 2.2 : 1.3}
              opacity={isLeader ? 1 : 0.7} strokeLinejoin="round" />
            <line x1={mx} y1={base} x2={mx} y2={base + 5} stroke={col} strokeWidth={isLeader ? 2 : 1.3} />
          </g>
        );
      })}
    </svg>
  );
}

/**
 * The legend: words first, notation underneath.
 *
 * <p>This used to read `β(2,7)  μ 0.86` as the WHOLE row, which is exact and tells an operator
 * nothing on its own. Three things a reader actually needs, in the order they need them: what the
 * router believes the arm scores, how much that belief could move, and how many outcomes it
 * rests on.
 *
 * <p>The band is not decoration. An arm at 0.86 ± 0.30 and an arm at 0.71 ± 0.28 are not ranked -
 * the bands overlap, so the visible gap is noise. Showing the mean alone invites exactly that
 * misreading, which is why the band is rendered at the same weight as the mean and not as a
 * footnote.
 *
 * <p><b>Where the notation went.</b> α and β are not banished - they moved from the primary read to
 * the tooltip and the reading guide, which is where they teach instead of gate. A reader who knows
 * the literature can still map every figure here back to it: the score is the posterior mean
 * μ = α/(α+β), the band is 2σ, and the outcome count is α+β-2. A reader who does not know it is no
 * longer asked to decode a distribution to find out which model is doing well.
 */
export function OverlayLegend({ arms }: { arms: ArmBelief[] }) {
  const ranked = [...arms].sort((p, q) => q.mean - p.mean);
  const leader = ranked[0]?.arm;
  return (
    <div className="mt-2 flex flex-wrap gap-x-4 gap-y-1.5">
      {ranked.map((a) => {
        const isLeader = a.arm === leader;
        const col = colorFor(arms, a.arm, arms.findIndex((x) => x.arm === a.arm));
        const n = observations(a.alpha, a.beta);
        const band = betaBand(a.alpha, a.beta);
        return (
          <span key={a.arm} className="inline-flex items-center gap-1.5 text-[11.5px]">
            <span aria-hidden className="inline-block w-3 rounded-full"
              style={{ height: isLeader ? 4 : 2, background: col }} />
            <span className={`font-data ${isLeader ? "text-ink" : "text-ink-soft"}`}>{a.arm}</span>
            <span className="font-data" style={{ color: isLeader ? col : "var(--color-ink-faint)" }}
              title={`Posterior mean μ = α/(α+β) = ${a.mean.toFixed(4)}, `
                + `from Beta(α=${fmt(a.alpha)}, β=${fmt(a.beta)})`}>
              {a.mean.toFixed(2)}
            </span>
            <span className="font-data text-ink-faint"
              title={"Roughly-95% credible band: ±2σ, where "
                + "σ = √(αβ / ((α+β)²(α+β+1))) is the posterior standard deviation."}>
              ±{band.toFixed(2)}
            </span>
            <span className="text-ink-faint" title={`α+β-2 = ${n}: the Beta(1,1) prior is not evidence.`}>
              {n === 0 ? "no outcomes yet" : `from ${n} outcome${n === 1 ? "" : "s"}`}
            </span>
            {n === 0 ? (
              <span className="rounded-full bg-surface px-1.5 py-0.5 text-[10px] font-medium text-ink-soft">
                cold start
              </span>
            ) : n < THIN_EVIDENCE_BELOW ? (
              <span className="rounded-full bg-warn/12 px-1.5 py-0.5 text-[10px] font-medium text-[#9a6516]">
                thin evidence
              </span>
            ) : null}
            {isLeader && (
              <span className="rounded-full bg-primary-wash px-1.5 py-0.5 text-[10px] font-medium text-primary-deep">
                most favored
              </span>
            )}
            {/* An arm warm-started from offline data says so. "Favoured because we watched it
                work" and "favoured because someone seeded it" are different facts, and only the
                first is a statement about this deployment's traffic. Silent at 0, which is most
                arms. */}
            {a.seeded_observations > 0 && (
              <span
                className="rounded-full border border-hairline px-1.5 py-0.5 text-[10px] text-ink-faint"
                title={`${fmt(a.seeded_observations)} of this belief is an offline prior; at least ${fmt(a.live_observations)} is your traffic`}
              >
                seeded {fmt(a.seeded_observations)}
              </span>
            )}
          </span>
        );
      })}
    </div>
  );
}

/** Colour is assigned by the arm's position in the workload's own arm list — stable within a card. */
function colorFor(arms: ArmBelief[], arm: string, fallbackIndex: number): string {
  const i = arms.findIndex((a) => a.arm === arm);
  return RAMP[((i < 0 ? fallbackIndex : i) + RAMP.length) % RAMP.length];
}

/** alpha/beta arrive as doubles; render them as integers when whole (the common case). */
function fmt(v: number): string {
  return Number.isInteger(v) ? String(v) : v.toFixed(1);
}
