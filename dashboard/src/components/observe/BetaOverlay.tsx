import { betaDensity, betaMean } from "@/lib/beta";
import type { ArmBelief } from "@/lib/bandit";

/**
 * P6b — the per-workload belief overlay: every arm's Beta density drawn on ONE shared [0,1] axis, so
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
        believed reward (success probability)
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

/** The legend: every arm with its β(α,β), posterior mean, and the current favorite called out. */
export function OverlayLegend({ arms }: { arms: ArmBelief[] }) {
  const ranked = [...arms].sort((p, q) => q.mean - p.mean);
  const leader = ranked[0]?.arm;
  return (
    <div className="mt-2 flex flex-wrap gap-x-4 gap-y-1.5">
      {ranked.map((a) => {
        const isLeader = a.arm === leader;
        const col = colorFor(arms, a.arm, arms.findIndex((x) => x.arm === a.arm));
        return (
          <span key={a.arm} className="inline-flex items-center gap-1.5 text-[11.5px]">
            <span aria-hidden className="inline-block w-3 rounded-full"
              style={{ height: isLeader ? 4 : 2, background: col }} />
            <span className={`font-data ${isLeader ? "text-ink" : "text-ink-soft"}`}>{a.arm}</span>
            <span className="font-data text-ink-faint">β({fmt(a.alpha)},{fmt(a.beta)})</span>
            <span className="font-data" style={{ color: isLeader ? col : "var(--color-ink-faint)" }}>
              μ {a.mean.toFixed(2)}
            </span>
            {isLeader && (
              <span className="rounded-full bg-primary-wash px-1.5 py-0.5 text-[10px] font-medium text-primary-deep">
                current favorite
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

/** α/β arrive as doubles; render them as integers when they are whole (the common case). */
function fmt(v: number): string {
  return Number.isInteger(v) ? String(v) : v.toFixed(1);
}
