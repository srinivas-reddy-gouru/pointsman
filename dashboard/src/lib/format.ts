/**
 * B.1 — ONE number vocabulary for the dashboard: compact on screen, exact on hover.
 * Every card, cell, and tooltip formats through here; `title={fullNumber(n)}` carries the
 * exact value. No locale surprises: fixed en-US style, Geist Mono renders it.
 */

/** 999 → "999" · 1000 → "1.0K" · 1234567 → "1.2M" · 8_100_000_000 → "8.1B" */
export function compactNumber(n: number): string {
  const abs = Math.abs(n);
  if (abs < 1000) return String(n);
  const units: [number, string][] = [[1e9, "B"], [1e6, "M"], [1e3, "K"]];
  for (const [div, suffix] of units) {
    if (abs >= div) {
      const v = n / div;
      return `${v >= 100 ? Math.round(v) : v.toFixed(1)}${suffix}`;
    }
  }
  return String(n);
}

/** Magnitude-aware money: $12.3K · $42.18 · $0.012 · $0.000033 — never "$0.0000" for nonzero. */
export function compactUsd(n: number): string {
  const abs = Math.abs(n);
  if (abs === 0) return "$0.00";
  if (abs >= 1000) return `$${compactNumber(Math.round(n))}`;
  if (abs >= 1) return `$${n.toFixed(2)}`;
  if (abs >= 0.01) return `$${n.toFixed(3)}`;
  // sub-cent: show enough significant digits that the number is never a fake zero
  const digits = Math.min(8, Math.max(4, 1 - Math.floor(Math.log10(abs)) + 1));
  return `$${n.toFixed(digits)}`;
}

/** The exact value for title= hovers. */
export function fullNumber(n: number): string {
  return n.toLocaleString("en-US", { maximumFractionDigits: 8 });
}

export function fullUsd(n: number): string {
  return `$${n.toLocaleString("en-US", { minimumFractionDigits: 2, maximumFractionDigits: 8 })}`;
}

/** 141.4 → "141 ms" · null → "—" (pre-V14 rows: absent, never zero). */
export function ms(n: number | null | undefined): string {
  return n == null ? "—" : `${Math.round(n)} ms`;
}

/** Axis-safe compact milliseconds: 1200 → "1.2K ms" (the space is load-bearing — "1.2Kms"
 *  is the bug this kills), 912 → "912 ms", null → "—". */
export function compactMs(n: number | null | undefined): string {
  return n == null ? "—" : `${compactNumber(Math.round(n))} ms`;
}

/** The delta vs a prior value: null when unrenderable (no prior / prior 0 — never "+∞%"). */
export function deltaPct(current: number, prior: number | null | undefined): number | null {
  if (prior == null || prior === 0) return null;
  return ((current - prior) / prior) * 100;
}

/** A prior window under this many requests is too small for ratios — every percentage
 *  against it is noise (a 3-request prior turns routine traffic into "1975%"). */
export const MIN_PRIOR_REQUESTS = 10;

export type ChipDecision =
  | { kind: "none" }                      // empty prior window — honest absence
  | { kind: "new" }                       // prior too small → "new traffic window"
  | { kind: "steady" }                    // |delta| < 1% → "— steady"
  | { kind: "pct"; pct: number };         // a meaningful percentage

/**
 * The one decision table for delta chips (B.1's noise-suppression ruling):
 * gate EVERY card on the prior window's REQUEST count — a tiny prior makes every
 * metric's ratio absurd, not just the requests card. A bare huge percentage over
 * a tiny prior must never render.
 */
export function chipFor(current: number, prior: number | null | undefined,
                        priorRequests: number | null | undefined): ChipDecision {
  if (priorRequests == null || priorRequests === 0) return { kind: "none" };
  if (priorRequests < MIN_PRIOR_REQUESTS) return { kind: "new" };
  const d = deltaPct(current, prior);
  if (d == null) return { kind: "none" };
  if (Math.abs(d) < 1) return { kind: "steady" };
  return { kind: "pct", pct: d };
}
