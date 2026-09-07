import { useId } from "react";
import { betaMean, betaPath, observations } from "@/lib/beta";

/**
 * P6a — the client-side Beta(α,β) density curve. The router's belief about one arm's reward rate,
 * drawn as a normalized density over [0,1] with the posterior mean marked and (optionally) the sampled
 * draw dotted. This is the shared belief-rendering primitive P6b reuses for the per-workload overlay.
 *
 * <p>The density is computed here, in the browser, from the α/β the decision logged — the gateway ships
 * the parameters, not a picture. β(1,1) (the cold-start prior) renders as the honest flat line: a real
 * "no belief yet" shape, not a fabricated bump.
 */
export function BetaCurve({ a, b, drew, chosen = false, width = 132, height = 34 }: {
  a: number;
  b: number;
  drew?: number | null;
  chosen?: boolean;
  width?: number;
  height?: number;
}) {
  const clipId = useId();
  const path = betaPath(a, b, width, height);
  const meanX = betaMean(a, b) * width;
  const stroke = chosen ? "var(--color-primary)" : "var(--color-ink-faint)";

  return (
    <svg width={width} height={height} viewBox={`0 0 ${width} ${height}`} role="img"
      aria-label={`believed reward ${betaMean(a, b).toFixed(2)} from ${observations(a, b)} outcomes`}>
      {chosen && (
        <path d={`${path} L${width},${height} L0,${height} Z`} fill="var(--color-primary-wash)" opacity={0.7}
          clipPath={`url(#${clipId})`} />
      )}
      <path d={path} fill="none" stroke={stroke} strokeWidth={1.5} strokeLinejoin="round" />
      <line x1={meanX} y1={1} x2={meanX} y2={height} stroke={stroke} strokeWidth={1}
        strokeDasharray="2 2" opacity={0.65} />
      {chosen && drew != null && (
        <circle cx={drew * width} cy={4} r={2.5} fill="var(--color-primary)" />
      )}
      <clipPath id={clipId}><rect x={0} y={0} width={width} height={height} /></clipPath>
    </svg>
  );
}

// The density/path math lives in @/lib/beta — shared verbatim with P6b's overlay, so the single-arm
// curve and the overlaid distributions can never drift apart.
