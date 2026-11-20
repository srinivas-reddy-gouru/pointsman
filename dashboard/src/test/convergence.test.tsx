import userEvent from "@testing-library/user-event";
/**
 * P6c — the convergence page + its derived rules. Pins:
 *  · the entropy/state rules are DERIVED, not decorative: uniform shares → 1.0 entropy → exploring;
 *    one dominant arm → low entropy → converged; a fall names narrowing. Thresholds exported so the
 *    chip tooltip shows the rule.
 *  · M-LEARNING-EMPTY (P6c): a zero-row response renders "Nothing to converge on yet", never blank
 *    charts. Mutation: fall through to the cards → red.
 *  · M-DISCLOSE-WHEN-SAMPLED (FE half): sample_rate < 1 surfaces the estimates banner.
 *  · M-NO-REGRET (FE half): the page's convergence framing is the observation note; no regret
 *    NUMBER is rendered (the note explaining WHY there is no regret is the one permitted mention).
 *  · settling: a bucket above the pending threshold is settling; the settling note names the rule.
 */
import { describe, expect, it, vi, beforeEach } from "vitest";
import { render, screen } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import type { Me } from "@/lib/api";
import type { ConvergenceBucket, ConvergenceResponse } from "@/lib/convergence";
import { isSettling, shareConvergence, shareEntropy } from "@/lib/convergence";

const { mockAuth, getMock } = vi.hoisted(() => ({
  mockAuth: { me: null as Me | null },
  getMock: vi.fn(),
}));
vi.mock("@/auth/AuthContext", () => ({ useAuth: () => ({ status: "authenticated", me: mockAuth.me }) }));
vi.mock("@/lib/convergence", async (orig) => ({
  ...(await orig<typeof import("@/lib/convergence")>()),   // keep the derived rules under test
  convergence: { page: async (days: number) => { const p = await getMock(days); return { ...p, total: p.items.length }; } },
}));

import Convergence from "@/pages/observe/Convergence";

const ADMIN: Me = { accountId: "a", username: "admin", role: "ADMIN", orgId: null, workspaces: [] };

function bucket(over: Partial<ConvergenceBucket>): ConvergenceBucket {
  return {
    bucket: "2026-07-10T00:00:00Z", task_type: "code", arm: "claude-sonnet-4-6",
    decisions: 40, settled: 36, pending: 4, mean_reward: 0.8,
    exploit: 30, explore: 6, cold_start: 4, ...over,
  };
}
function response(items: ConvergenceBucket[], sampleRate = 1): ConvergenceResponse {
  return { range_days: 12, granularity: "day", items,
    disclosures: { sample_rate: sampleRate, dropped_total: 0 } };
}

function renderPage() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}>
      <MemoryRouter><Convergence /></MemoryRouter>
    </QueryClientProvider>,
  );
}

beforeEach(() => {
  getMock.mockReset();
  mockAuth.me = ADMIN;
});

// ── the derived rules ──────────────────────────────────────────────────────────────

describe("traffic spread + convergence state - derived, thresholds visible", () => {
  it("evenly split traffic has entropy 1.0 and reads 'exploring'", () => {
    expect(shareEntropy([0.25, 0.25, 0.25, 0.25])).toBeCloseTo(1.0, 9);
    expect(shareConvergence(1.0, 1.0)).toBe("exploring");
  });

  it("one dominant arm has low entropy and reads 'converged'", () => {
    const h = shareEntropy([0.9, 0.05, 0.03, 0.02]);
    expect(h).toBeLessThan(0.55);
    expect(shareConvergence(0.97, h)).toBe("converged");
  });

  it("a falling entropy that hasn't crossed the converged bar reads 'narrowing'", () => {
    expect(shareConvergence(0.95, 0.75)).toBe("narrowing");
  });

  it("a flat, high entropy stays 'exploring' - no trend is not narrowing", () => {
    expect(shareConvergence(0.9, 0.88)).toBe("exploring");
  });

  it("a single-arm workload has zero entropy (one arm IS the whole share)", () => {
    expect(shareEntropy([1])).toBe(0);
  });
});

describe("settling - the partial-denominator guard", () => {
  it("a bucket with >25% pending is settling; at or below is not", () => {
    expect(isSettling(30, 100)).toBe(true);
    expect(isSettling(25, 100)).toBe(false);
    expect(isSettling(0, 100)).toBe(false);
  });

  it("an empty bucket is not settling (no denominator to be partial)", () => {
    expect(isSettling(0, 0)).toBe(false);
  });
});

// ── the page ───────────────────────────────────────────────────────────────────────

describe("Convergence page", () => {
  it("M-LEARNING-EMPTY: a zero-row response renders the empty state, never blank charts", async () => {
    getMock.mockResolvedValue(response([]));
    renderPage();
    expect(await screen.findByText(/Nothing to converge on yet/i)).toBeInTheDocument();
  });

  it("M-DISCLOSE-WHEN-SAMPLED: sample_rate < 1 surfaces the shares-are-estimates banner", async () => {
    getMock.mockResolvedValue(response([bucket({})], 0.25));
    renderPage();
    expect(await screen.findByText(/25% sample \| shares and counts are estimates/i)).toBeInTheDocument();
  });

  it("renders a workload card with the legend, the spread caption, and the derived chip", async () => {
    getMock.mockResolvedValue(response([
      bucket({ arm: "claude-sonnet-4-6", decisions: 90 }),
      bucket({ arm: "gpt-4o", decisions: 10, mean_reward: 0.4 }),
    ]));
    renderPage();
    expect(await screen.findByText("code")).toBeInTheDocument();
    expect(screen.getByText("claude-sonnet-4-6")).toBeInTheDocument();
    expect(screen.getByText("converged")).toBeInTheDocument();   // 90/10 split → low entropy

    // The caption leads with the phrase and keeps the entropy beside it. "0.47" is a number a
    // reader cannot anchor; "mostly going to one model" is the same fact, already anchored.
    const spread = screen.getByTestId("spread-code");
    expect(spread.textContent).toMatch(/now (mostly going to|almost entirely on) one model/);
    expect(spread.textContent).toMatch(/\(\d\.\d{2} then \d\.\d{2}\)/);
  });

  it("leads each workload with a sentence, and it never claims the router chose correctly", async () => {
    getMock.mockResolvedValue(response([
      bucket({ arm: "claude-sonnet-4-6", decisions: 90 }),
      bucket({ arm: "gpt-4o", decisions: 10, mean_reward: 0.4 }),
    ]));
    renderPage();
    await screen.findByText("code");
    const reading = screen.getByTestId("spread-reading-code");
    expect(reading.textContent).toContain("claude-sonnet-4-6");
    expect(reading.textContent).toMatch(/made up its mind/i);
    // Ruling E in the generated copy, not only in the static banner beside it
    expect(reading.textContent).not.toMatch(/\bbest\b|\bcorrect\b|\bright model\b/i);
  });

  it("M-NO-REGRET: the observation framing renders; no regret number does", async () => {
    getMock.mockResolvedValue(response([bucket({})]));
    renderPage();
    expect(await screen.findByText(/observation, not a verdict/i)).toBeInTheDocument();
    expect(screen.queryByText(/regret[:=]?\s*\d/i)).toBeNull();   // never a regret NUMBER
  });

  it("the settling note names the rule when a trailing bucket is mostly pending", async () => {
    getMock.mockResolvedValue(response([
      bucket({ bucket: "2026-07-09T00:00:00Z", pending: 2, settled: 38 }),
      bucket({ bucket: "2026-07-10T00:00:00Z", pending: 30, settled: 10 }),
    ]));
    renderPage();
    expect(await screen.findByText(/not settled yet/i)).toBeInTheDocument();
    expect(screen.getByText(/they will move/i)).toBeInTheDocument();
  });

  it("the explore/exploit mix card renders with its provenance legend", async () => {
    getMock.mockResolvedValue(response([bucket({})]));
    renderPage();
    expect(await screen.findByText("Explore vs exploit")).toBeInTheDocument();
    // the legend says what each word MEANS rather than restating it in the algorithm's terms
    expect(screen.getByText(/exploit - took the model it currently favours/i)).toBeInTheDocument();
    expect(screen.getByText(/explore - tried another one anyway/i)).toBeInTheDocument();
  });
});

it("does not infer convergence from a complete search result that excludes other arms",async()=>{
  getMock.mockResolvedValue(response([bucket({arm:"arm-only",decisions:90})]));renderPage();
  await screen.findByText("arm-only");
  await userEvent.type(screen.getByRole("searchbox",{name:"Search convergence observations"}),"arm-only");
  expect(screen.queryByText("converged")).not.toBeInTheDocument();
  expect(screen.getByText(/arm search cannot establish convergence/)).toBeInTheDocument();
});
