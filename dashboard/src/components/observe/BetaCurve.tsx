import { useId } from "react";
import { betaMean } from "@/lib/decisions";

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
      aria-label={`belief β(${a}, ${b}), mean ${betaMean(a, b).toFixed(2)}`}>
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

/** Sample the (unnormalized) Beta density on a grid, scale to the box height. Endpoints clamped off 0/1
 *  so the a<1 / b<1 singularities don't blow up the curve. */
function betaPath(a: number, b: number, w: number, h: number): string {
  const N = 48;
  const ys: number[] = [];
  let max = 0;
  for (let i = 0; i <= N; i++) {
    const x = Math.min(Math.max(i / N, 1e-4), 1 - 1e-4);
    const d = Math.pow(x, a - 1) * Math.pow(1 - x, b - 1);
    ys.push(d);
    if (d > max) max = d;
  }
  if (max <= 0) max = 1;
  const pts: string[] = [];
  for (let j = 0; j <= N; j++) {
    const px = (j / N) * w;
    const py = h - (ys[j] / max) * (h - 2) - 1;
    pts.push(`${px.toFixed(1)},${py.toFixed(1)}`);
  }
  return "M" + pts.join(" L");
}
