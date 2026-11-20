import { describe, expect, it } from "vitest";
import { render, screen } from "@testing-library/react";
import { parsePosteriors, type Decision } from "@/lib/decisions";
import { DecisionDetail } from "@/components/observe/DecisionDetail";

/**
 * The wire shape of `posteriors`, taken from the WRITER rather than from what the UI hoped for.
 *
 * <p>This is the regression pin for a bug that took the whole Learning page down on any row click
 * with "TypeError: arms.map is not a function", and that the existing suite could not see. The
 * client typed the column `PosteriorArm[]` and its comment said the server parsed it; both were
 * wrong. `OpsDecisionQueryService` reads the TEXT column through `parse()` and forwards the
 * JsonNode untouched, while `DecisionLogger` writes an object keyed by arm id. The Learning test's
 * fixture hand-built the array the UI wanted, so fixture and code agreed with each other about a
 * wire neither had read.
 *
 * <p>The fixtures below are therefore transcribed from the Java writers:
 *   - `DecisionLogger.logBandit` writes `json(Map<String, Beta>)`, and
 *     `ThompsonSampling.Beta` is `record Beta(double alpha, double beta)`.
 *   - `DecisionLogger.logLints` writes `json(snapshot)` from `LinTSStrategy`, which puts
 *     `sampler`, `v`, and then per-arm either `{theta, chol}` or the string "prior".
 */

/** Exactly what logBandit persists for a Thompson decision over two candidates. */
const THOMPSON_WIRE = {
  "claude-sonnet-4-6": { alpha: 28.0, beta: 7.0 },
  "gpt-4o": { alpha: 6.0, beta: 11.0 },
};

/** Exactly what logLints persists: metadata keys plus per-arm linear-model snapshots. */
const LINTS_WIRE = {
  sampler: "lints",
  v: 12,
  "claude-sonnet-4-6": { theta: [0.4, -0.2], chol: [[1, 0], [0, 1]] },
  "gpt-4o": "prior",
};

describe("parsePosteriors reads the column the gateway actually writes", () => {
  it("turns the Thompson object into per-arm Beta records", () => {
    const snap = parsePosteriors(THOMPSON_WIRE);
    expect(snap).toEqual({
      kind: "beta",
      arms: [
        { arm: "claude-sonnet-4-6", a: 28, b: 7 },
        { arm: "gpt-4o", a: 6, b: 11 },
      ],
    });
  });

  it("recognises a LinTS snapshot and refuses to treat it as a Beta", () => {
    // Drawing theta/chol as a Beta curve would be a fabricated belief - the exact thing the
    // learning surfaces are not allowed to do. Naming the arms is all this shape supports.
    const snap = parsePosteriors(LINTS_WIRE);
    expect(snap).toEqual({ kind: "lints", arms: ["claude-sonnet-4-6", "gpt-4o"] });
  });

  it("still accepts the array form, so a fixture or a future reshape keeps working", () => {
    expect(parsePosteriors([{ arm: "gpt-4o", a: 3, b: 2 }]))
      .toEqual({ kind: "beta", arms: [{ arm: "gpt-4o", a: 3, b: 2 }] });
  });

  it("names an arm it cannot draw rather than dropping it", () => {
    const snap = parsePosteriors({ "gpt-4o": { alpha: 3, beta: 2 }, "haiku": { theta: [1] } });
    expect(snap).toEqual({ kind: "beta", arms: [{ arm: "gpt-4o", a: 3, b: 2 }, { arm: "haiku" }] });
  });

  it("reads every un-renderable input as an honest absence, never as a crash", () => {
    for (const bad of [null, undefined, "{}", 42, {}, [], { sampler: "lints" }]) {
      expect(parsePosteriors(bad)).toBeNull();
    }
  });
});

function decision(over: Partial<Decision> = {}): Decision {
  return {
    decision_id: "d-1", ts: "2026-07-18T14:32:07Z", tenant: "org-a", task_type: "code",
    strategy: "bandit", provenance: "posterior", action: "claude-sonnet-4-6",
    served_arm: null, candidates: null, candidate_count: 2, propensity: null,
    posteriors: THOMPSON_WIRE, params_version: 412, reward: 0.81, latency_ms: 900,
    cost_usd: 0.01, feedback_score: null, reward_at: "2026-07-18T14:33:00Z",
    reward_components: { latency: 0.9, cost: 0.4 }, weights: { latency: 0.3, cost: 0.2 },
    ...over,
  };
}

describe("the decision detail survives every real posteriors shape", () => {
  it("renders the Thompson snapshot the gateway writes, without throwing", () => {
    // Before the fix this threw TypeError on the object form and the page's error boundary
    // swallowed the click.
    render(<DecisionDetail decision={decision()} onClose={() => {}} />);
    expect(screen.getByText("Why this model")).toBeInTheDocument();
    expect(screen.getByText("33 outcomes")).toBeInTheDocument();   // 28 + 7 - 2
    expect(screen.getByText("15 outcomes")).toBeInTheDocument();   // 6 + 11 - 2
  });

  it("discloses a LinTS row instead of drawing a curve it does not have", () => {
    render(<DecisionDetail decision={decision({ posteriors: LINTS_WIRE, strategy: "lints" })}
      onClose={() => {}} />);
    expect(screen.getByText(/routed by LinTS/i)).toBeInTheDocument();
    expect(screen.getByText(/claude-sonnet-4-6, gpt-4o/)).toBeInTheDocument();
    expect(screen.queryByRole("img", { name: /believed reward/i })).toBeNull();
  });

  it("shows the honest empty state when the column held nothing usable", () => {
    render(<DecisionDetail decision={decision({ posteriors: null })} onClose={() => {}} />);
    expect(screen.getByText(/No belief snapshot was recorded/i)).toBeInTheDocument();
  });
});
