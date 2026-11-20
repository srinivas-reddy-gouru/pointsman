import { describe, expect, it } from "vitest";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { betaBand, betaMean, observations, THIN_EVIDENCE_BELOW } from "@/lib/beta";
import { OverlayLegend } from "@/components/observe/BetaOverlay";
import { ReadingGuide, Term } from "@/components/observe/ReadingGuide";

/**
 * The teaching copy is load-bearing, so it is pinned like any other behavior.
 *
 * <p>These screens render numbers whose meaning is not self-evident, and the failure they guard
 * against is silent: copy gets trimmed in a later refactor, the numbers stay, and the page goes back
 * to showing state without a story. A pin on the SENTENCE is the only thing that notices.
 *
 * <p>What is pinned is the reader's question being answered, not the wording. Each assertion targets
 * the specific misreading it prevents - a mean without its band, a ranking built on nine outcomes, a
 * cache hit rate read as a fault - so rewording is free but deleting the answer is not.
 */

const arms = (xs: [string, number, number][]) => xs.map(([arm, alpha, beta]) => ({
  arm, alpha, beta, mean: betaMean(alpha, beta),
  // main's warm-start split; these fixtures seed nothing.
  seeded_observations: 0, live_observations: Math.max(0, alpha + beta - 2),
}));

describe("the belief legend reads without a bandit paper", () => {
  it("shows a score, its band, and the outcome count - never bare alpha/beta notation", () => {
    // Beta(9,3): 10 outcomes behind it, so the row must say so rather than print the parameters.
    render(<OverlayLegend arms={arms([["gpt-4o", 9, 3], ["haiku", 4, 4]])} />);

    expect(screen.getByText(betaMean(9, 3).toFixed(2))).toBeInTheDocument();
    expect(screen.getByText(`\u00b1${betaBand(9, 3).toFixed(2)}`)).toBeInTheDocument();
    expect(screen.getByText(`from ${observations(9, 3)} outcomes`)).toBeInTheDocument();

    // The notation is not banished - it moved. What must never come back is notation as the
    // PRIMARY read, so the legend's own text stays plain and alpha/beta live in the tooltip.
    expect(screen.queryByText(/β\(/)).toBeNull();      // no bare Beta(a,b) as the row's text
    expect(screen.queryByText(/^μ /)).toBeNull();      // no bare "mu 0.86" as the row's text
  });

  it("keeps alpha, beta, mu and sigma reachable in the tooltips, for a reader who knows them", () => {
    // Ruled after the first pass: these pages explain a bandit, so the notation has to be
    // available - just not as the only thing on offer. Every figure maps back to the literature.
    render(<OverlayLegend arms={arms([["gpt-4o", 9, 3]])} />);

    expect(screen.getByText(betaMean(9, 3).toFixed(2)).getAttribute("title"))
      .toMatch(/μ = α\/\(α\+β\).*Beta\(α=9, β=3\)/);
    expect(screen.getByText(`±${betaBand(9, 3).toFixed(2)}`).getAttribute("title"))
      .toMatch(/±2σ/);
    expect(screen.getByText("from 10 outcomes").getAttribute("title"))
      .toMatch(/α\+β-2/);
  });

  it("calls a cold-start arm cold, not a zero-scoring one", () => {
    render(<OverlayLegend arms={arms([["gpt-4o", 9, 3], ["new-model", 1, 1]])} />);
    expect(screen.getByText("cold start")).toBeInTheDocument();
    expect(screen.getByText("no outcomes yet")).toBeInTheDocument();
  });

  it("flags thin evidence, which is the whole point of showing the count", () => {
    // Nine outcomes: the case the operator asked about. A ranking off this is close to arbitrary.
    render(<OverlayLegend arms={arms([["a", 7, 4], ["b", 3, 3]])} />);
    expect(observations(7, 4)).toBeLessThan(THIN_EVIDENCE_BELOW);
    expect(screen.getAllByText("thin evidence").length).toBeGreaterThan(0);
  });

  it("labels the leader as favored, never as best - a measurement, not a verdict", () => {
    render(<OverlayLegend arms={arms([["gpt-4o", 40, 5], ["haiku", 10, 20]])} />);
    expect(screen.getByText("most favored")).toBeInTheDocument();
    expect(screen.queryByText(/\bbest\b/i)).toBeNull();
  });
});

describe("observations() counts evidence, not prior mass", () => {
  it("reads the flat Beta(1,1) prior as zero outcomes, not two", () => {
    expect(observations(1, 1)).toBe(0);
    expect(observations(9, 3)).toBe(10);
  });

  it("never returns a negative count for a sub-prior posterior", () => {
    expect(observations(0.5, 0.5)).toBe(0);
  });
});

describe("the reading guide announces itself before it is opened", () => {
  it("shows its summary collapsed and its terms only once expanded", async () => {
    render(
      <ReadingGuide summary="What a score and a band mean">
        <Term label="The score">is the reward the router expects.</Term>
      </ReadingGuide>,
    );
    expect(screen.getByText("What a score and a band mean")).toBeInTheDocument();
    expect(screen.queryByText("The score")).toBeNull();

    await userEvent.click(screen.getByRole("button", { name: /what a score/i }));
    expect(screen.getByText("The score")).toBeInTheDocument();
  });
});
