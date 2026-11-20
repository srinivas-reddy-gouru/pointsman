/**
 * Slice 3c — the recomposed LimitCell (3b's bar folded into 2b's limit picture). Pins:
 *  · M-BAR-DENOMINATOR-IS-ROLLUP: the bar's denominator is the ROLLUP's as-of effective, never the clamp's
 *    current one. Mutation: use the current effective → the divergence row shows 170% not 113% → red.
 *  · M-CELL-ONE-VOCABULARY: one renderer for every branch — a clamped limit says "set $X ↓ source" (never
 *    "inherit") from the NO-ROLLUP path too. Mutation: fork the renderer → red.
 *  · M-DIVERGENCE-REACHABLE: a since-set budget discloses from the uncapped path. Mutation: early-return
 *    before the divergence check → red.
 *  · M-NO-DOUBLE-PRINT: effective renders once — bar-only when set == effective == rollup effective (no
 *    second limit line).
 */
import { describe, it, expect } from "vitest";
import { render, screen } from "@testing-library/react";
import { LimitCell } from "@/components/hierarchy/cells";
import type { EffectiveLimits, RollupView } from "@/lib/hierarchy";

const NV = { set: null, effective: null, ceiling: null, ceiling_source: null };
const budget = (set: number | null, effective: number | null, source: string | null): EffectiveLimits =>
  ({ rpm: NV, tpm: NV, budget_usd: { set, effective, ceiling: effective, ceiling_source: source }, concurrency: NV });
const rollup = (spend: number, effective: number | null, util: number | null): RollupView =>
  ({ spend_usd: spend, effective_usd: effective, utilization: util });

function cell(props: { eff: EffectiveLimits | null; rollup?: RollupView | null; jobRan?: boolean }) {
  return render(<table><tbody><tr><td><LimitCell {...props} /></td></tr></tbody></table>);
}

describe("LimitCell 3c recomposition", () => {
  it("M-BAR-DENOMINATOR-IS-ROLLUP: bar is spend / rollup-effective, not the current clamp (divergence)", () => {
    // as-of $300 (spent $340 → 113%); the limit has since been tightened to $200
    cell({ eff: budget(200, 200, "key"), rollup: rollup(340, 300, 1.133) });
    const bar = screen.getByTestId("util-over");
    expect(bar).toHaveTextContent("$300");   // the bar's denominator is the ROLLUP effective
    expect(bar).toHaveTextContent("113%");    // 340/300, NOT 340/200 (170%)
    expect(screen.queryByText(/170%/)).toBeNull();
    // and the current limit is disclosed, not hidden
    expect(screen.getByTestId("cell-diverged")).toHaveTextContent("limit now $200");
    expect(screen.getByTestId("cell-diverged")).toHaveTextContent("changed since");
  });

  it("M-CELL-ONE-VOCABULARY: a clamped limit from the NO-ROLLUP path says 'set', never 'inherit'", () => {
    cell({ eff: budget(500, 300, "org"), rollup: null, jobRan: true });
    expect(screen.getByTestId("cell-zero")).toHaveTextContent("$0 | no spend");
    const note = screen.getByTestId("cell-clamped");
    expect(note).toHaveTextContent("set $500");
    expect(note).toHaveTextContent("$300");
    expect(note).toHaveTextContent("org");
    expect(note).not.toHaveTextContent("inherit");
  });

  it("the genuinely inherited no-rollup case keeps its provenance", () => {
    cell({ eff: budget(null, 300, "org"), rollup: null, jobRan: false });
    expect(screen.getByTestId("cell-unknown")).toHaveTextContent("-");
    const note = screen.getByTestId("cell-inherit");
    expect(note).toHaveTextContent("inherit -> $300");
    expect(note).toHaveTextContent("org");
  });

  it("M-DIVERGENCE-REACHABLE: a since-set budget discloses from the UNCAPPED path", () => {
    // rollup ran while uncapped ($92, no bar); a $200 budget has since been set
    cell({ eff: budget(200, 200, "key"), rollup: rollup(92, null, null) });
    expect(screen.getByTestId("cell-uncapped")).toHaveTextContent("was uncapped");
    expect(screen.getByTestId("cell-diverged")).toHaveTextContent("limit now $200");
  });

  it("M-NO-DOUBLE-PRINT: set == effective == rollup effective -> the bar only, no second limit line", () => {
    cell({ eff: budget(300, 300, "key"), rollup: rollup(340, 300, 1.133) });
    expect(screen.getByTestId("util-over")).toHaveTextContent("$340");
    expect(screen.queryByTestId("cell-clamped")).toBeNull();
    expect(screen.queryByTestId("cell-inherit")).toBeNull();
    expect(screen.queryByTestId("cell-diverged")).toBeNull();
  });

  it("genuinely uncapped (no divergence) -> '$92 | no budget', no bar, no note", () => {
    cell({ eff: budget(null, null, null), rollup: rollup(92, null, null) });
    const line1 = screen.getByTestId("cell-uncapped");
    expect(line1).toHaveTextContent("no budget");
    expect(line1).not.toHaveTextContent("was uncapped");
    expect(screen.queryByTestId("cell-diverged")).toBeNull();
  });

  it("no rollup + job never ran -> '-' with the limit still shown", () => {
    cell({ eff: budget(300, 300, "key"), rollup: null, jobRan: false });
    expect(screen.getByTestId("cell-unknown")).toHaveTextContent("-");
    expect(screen.getByText(/limit \$300/)).toBeInTheDocument();
  });
});
