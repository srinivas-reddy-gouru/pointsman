/**
 * P6b — the belief-state page + the convergence rule. Pins:
 *  · M-THREE-STATES-DISTINCT (the FE half of M-LEARNING-NOT-FETCHED): bandit-off, never-fetched, and
 *    live-but-no-workloads each render their OWN panel — never blank cards, never the same copy.
 *    Mutation: collapse any two into one branch → red.
 *  · M-LINTS-DISCLOSED (FE half): the LinTS note shows whenever the count > 0, and never as a Beta card.
 *    Mutation: hide the note → red.
 *  · the convergence chip is DERIVED from α/β, not decoration — separated beliefs read "converged",
 *    overlapping ones read "still exploring", one arm makes no convergence claim.
 */
import { describe, expect, it, vi, beforeEach } from "vitest";
import { fireEvent, render, screen } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import type { Me } from "@/lib/api";
import type { BeliefState as BeliefStateData } from "@/lib/bandit";
import { convergence } from "@/lib/beta";

const { mockAuth, stateMock, costStateMock } = vi.hoisted(() => ({
  mockAuth: { me: null as Me | null },
  stateMock: vi.fn(),
  costStateMock: vi.fn(),
}));
vi.mock("@/auth/AuthContext", () => ({ useAuth: () => ({ status: "authenticated", me: mockAuth.me }) }));
vi.mock("@/lib/bandit", async (orig) => ({
  ...(await orig<typeof import("@/lib/bandit")>()),
  bandit: { page: async () => { const p = await stateMock(); return { ...p, items: p.workloads, total: p.workloads.length }; }, costState: costStateMock },
}));

import BeliefStatePage from "@/pages/observe/BeliefState";

const ADMIN: Me = { accountId: "a", username: "admin", role: "ADMIN", orgId: null, workspaces: [] };

function base(over: Partial<BeliefStateData>): BeliefStateData {
  return {
    enabled: true, fetched: true, version: 412, fetched_at: new Date().toISOString(),
    age_seconds: 3, poll_interval_ms: 10000, lints_key_count: 0,
    workloads: [{
      sampling_key: "org-a:code", tenant: "org-a", task_type: "code",
      reward_composition: "additive",
      arms: [
        { arm: "claude-sonnet-4-6", alpha: 31, beta: 8, mean: 31 / 39, seeded_observations: 0, live_observations: 37 },
        { arm: "gpt-4o", alpha: 7, beta: 13, mean: 7 / 20, seeded_observations: 0, live_observations: 18 },
      ],
    }],
    ...over,
  };
}

function renderPage() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}>
      <MemoryRouter><BeliefStatePage /></MemoryRouter>
    </QueryClientProvider>,
  );
}

beforeEach(() => {
  stateMock.mockReset();
  costStateMock.mockReset();
  costStateMock.mockResolvedValue({ learn_from_direct: "off", page: 0, size: 100, total_items: 0, scopes: [] });
  mockAuth.me = ADMIN;
});

// ── cost learning (16 Oct 2026) ────────────────────────────────────────────────────────

describe("cost learning - the gateway's own cost belief, never drawn as a Beta", () => {
  it("M-COST-LEARNING-SHOWN: each lowest-cost member shows its learned multiplier, completion and evidence", async () => {
    stateMock.mockResolvedValue(base({}));
    costStateMock.mockResolvedValue({ learn_from_direct: "observe", page: 0, size: 100, total_items: 1, scopes: [
      { kind: "group", tenant: "org-a", name: "support-cheap", members: [
        { provider: "deepseek", model: "deepseek-flash", observations: 412.4, cost_vs_declared: 1.8612, completed: 0.991, price: "declared" },
        { provider: "openai", model: "gpt-5-mini", observations: 0, cost_vs_declared: 1, completed: 0.9, price: "declared" },
      ] },
    ] });
    renderPage();
    const card = await screen.findByTestId("cost-scope-support-cheap");
    expect(card).toHaveTextContent("lowest-cost group");
    expect(card).toHaveTextContent("1.86x");
    expect(card).toHaveTextContent("99%");
    expect(card).toHaveTextContent("412.4");
    expect(card).toHaveTextContent("none yet");          // no observation: the declared price alone, said plainly
    expect(card).toHaveTextContent("org-a");             // an operator sees whose state it is
    expect(screen.getByTestId("learn-from-direct")).toHaveTextContent("observe");
    expect(screen.queryByTestId("cost-price-note")).toBeNull();
  });

  it("M-COST-ARM-IDENTITY: the same model behind two providers is two rows, each with its provider", async () => {
    stateMock.mockResolvedValue(base({}));
    costStateMock.mockResolvedValue({ learn_from_direct: "off", page: 0, size: 100, total_items: 1, scopes: [
      { kind: "group", tenant: "org-a", name: "two-hosts", members: [
        { provider: "host-a", model: "llama-70b", observations: 40, cost_vs_declared: 1.2, completed: 0.6, price: "declared" },
        { provider: "host-b", model: "llama-70b", observations: 40, cost_vs_declared: 0.9, completed: 0.99, price: "declared" },
      ] },
    ] });
    renderPage();
    const card = await screen.findByTestId("cost-scope-two-hosts");
    const rows = card.querySelectorAll("tbody tr");
    expect(rows).toHaveLength(2);
    expect(rows[0]).toHaveTextContent("host-a");
    expect(rows[0]).toHaveTextContent("60%");
    expect(rows[1]).toHaveTextContent("host-b");
    expect(rows[1]).toHaveTextContent("99%");
  });

  it("M-COST-FREE-PRICE: a declared-free model reads free and an unpriced one reads no price, never as a multiplier", async () => {
    stateMock.mockResolvedValue(base({}));
    costStateMock.mockResolvedValue({ learn_from_direct: "off", page: 0, size: 100, total_items: 1, scopes: [
      { kind: "group", tenant: "org-a", name: "mixed-prices", members: [
        { provider: "local", model: "llama-local", observations: 0, cost_vs_declared: null, completed: 0.97, price: "free" },
        { provider: "lab", model: "mystery", observations: 0, cost_vs_declared: null, completed: 0.9, price: "unknown" },
      ] },
    ] });
    renderPage();
    const card = await screen.findByTestId("cost-scope-mixed-prices");
    const rows = card.querySelectorAll("tbody tr");
    expect(rows[0]).toHaveTextContent("free");
    expect(rows[1]).toHaveTextContent("no price");
    expect(rows[0]).not.toHaveTextContent(/\dx/);
    expect(rows[1]).not.toHaveTextContent(/\dx/);
    expect(screen.getByTestId("cost-price-note")).toHaveTextContent("never treated as free");
  });

  it("with no cost state it says so, and a tenant is told it is their organization", async () => {
    mockAuth.me = { ...ADMIN, role: "TENANT_ADMIN", orgId: "org-a" } as Me;
    stateMock.mockResolvedValue(base({}));
    renderPage();
    expect(await screen.findByTestId("cost-learning-empty")).toHaveTextContent("for your organization");
  });
});

// ── the convergence rule (the unit) ────────────────────────────────────────────────

describe("convergence - derived from the belief, not decoration", () => {
  it("a clear leader over a beaten rival reads 'converged'", () => {
    expect(convergence([{ alpha: 31, beta: 8 }, { alpha: 7, beta: 13 }]).state).toBe("converged");
  });

  it("overlapping, barely-observed arms read 'still exploring' - a big mean gap is NOT enough when both are uncertain", () => {
    // means .57 vs .43 but only ~7 observations each: the curves still overlap heavily
    expect(convergence([{ alpha: 4, beta: 3 }, { alpha: 3, beta: 4 }]).state).toBe("exploring");
  });

  it("a single arm makes no convergence claim", () => {
    expect(convergence([{ alpha: 20, beta: 9 }]).state).toBe("single");
  });

  it("the flat cold-start prior on every arm is 'still exploring', never 'converged'", () => {
    expect(convergence([{ alpha: 1, beta: 1 }, { alpha: 1, beta: 1 }]).state).toBe("exploring");
  });
});

// ── M-THREE-STATES-DISTINCT ────────────────────────────────────────────────────────

describe("the three states stay distinct", () => {
  it("bandit OFF renders its own panel - a config truth, not a failed learner", async () => {
    stateMock.mockResolvedValue(base({ enabled: false, fetched: false, version: null, workloads: [], age_seconds: null }));
    renderPage();
    expect(await screen.findByText(/Bandit routing is switched off/i)).toBeInTheDocument();
    expect(screen.queryByText(/hasn't arrived yet/i)).toBeNull();
  });

  it("enabled but NEVER FETCHED renders the 'learning hasn't arrived' panel", async () => {
    stateMock.mockResolvedValue(base({ enabled: true, fetched: false, version: null, workloads: [], age_seconds: null }));
    renderPage();
    expect(await screen.findByText(/Learning hasn't arrived yet/i)).toBeInTheDocument();
    expect(screen.queryByText(/switched off/i)).toBeNull();
  });

  it("live registry with no workloads for this scope is its OWN state, not 'never fetched'", async () => {
    stateMock.mockResolvedValue(base({ workloads: [] }));
    renderPage();
    expect(await screen.findByText(/No bandit-routed workloads yet/i)).toBeInTheDocument();
    expect(screen.queryByText(/hasn't arrived yet/i)).toBeNull();
    expect(screen.queryByText(/switched off/i)).toBeNull();
  });
});

// ── the populated view ─────────────────────────────────────────────────────────────

describe("the populated belief view", () => {
  it("leads each workload with a sentence that names the favoured model, before any chart", async () => {
    // The card used to open on a density overlay whose only statement of the leader was a "most
    // favored" chip in the legend. It now opens on a sentence, which is the thing a reader can act
    // on without decoding anything - and the sentence is derived from the same alpha and beta the
    // chart is, so the two cannot disagree.
    stateMock.mockResolvedValue(base({}));
    renderPage();
    expect(await screen.findByText("code")).toBeInTheDocument();
    const reading = screen.getByTestId("reading-code");
    expect(reading.textContent).toContain("claude-sonnet-4-6");
    expect(reading.textContent).toMatch(/settled on/i);
    // and never the verdict Ruling E forbids
    expect(reading.textContent).not.toMatch(/\bbest\b/i);
  });

  it("shows the scores with their margins by default, and the distributions only on request", async () => {
    // Progressive disclosure, not simplification: an interval is the form a non-statistical reader
    // has already been trained on by polls and trial results, so it leads; the Beta densities say
    // something the interval cannot (the SHAPE of a belief) and stay one click away.
    stateMock.mockResolvedValue(base({}));
    renderPage();
    expect(await screen.findByTestId("scoreline-row-claude-sonnet-4-6")).toBeInTheDocument();
    expect(screen.queryByText("most favored")).not.toBeInTheDocument();

    fireEvent.click(screen.getByTestId("toggle-curves-code"));
    expect(screen.getByText("most favored")).toBeInTheDocument();
    expect(screen.queryByTestId("scoreline-row-claude-sonnet-4-6")).not.toBeInTheDocument();
  });

  it("teaches where the numbers come from with a demonstration, marked as not the reader's data", async () => {
    // "How is this graph generated" was the question asked of this page, and it is not answerable
    // in prose: the answer is two counters going up. The panel is interactive so the reader can
    // watch that happen, and labelled twice so a screenshot of it can never pass for live traffic.
    stateMock.mockResolvedValue(base({}));
    renderPage();
    const demo = await screen.findByTestId("how-it-learns");
    expect(demo.textContent).toContain("a demonstration, not your traffic");
    expect(screen.getByTestId("demo-count").textContent).toContain("0 calls sent");

    fireEvent.click(screen.getByTestId("demo-step-25"));
    expect(screen.getByTestId("demo-count").textContent).toContain("25 calls sent");
    // 25 calls is deliberately not enough to separate models 10 points apart - the demo's lesson
    expect(screen.getByTestId("demo-narration").textContent).toMatch(/too early|cannot tell/i);
  });

  it("states the snapshot ceiling rather than inventing a trajectory chart", async () => {
    stateMock.mockResolvedValue(base({}));
    renderPage();
    expect(await screen.findByText(/not a\s+history/i)).toBeInTheDocument();
  });

  it("M-LINTS-DISCLOSED: a LinTS count surfaces the note, and never a Beta card", async () => {
    stateMock.mockResolvedValue(base({ lints_key_count: 2 }));
    renderPage();
    expect(await screen.findByText(/route via LinTS/i)).toBeInTheDocument();
  });

  it("no LinTS note when the count is zero (no clutter, no false implication)", async () => {
    stateMock.mockResolvedValue(base({ lints_key_count: 0 }));
    renderPage();
    await screen.findByText("code");
    expect(screen.queryByText(/route via LinTS/i)).toBeNull();
  });

  it("the liveness strip shows the version and a live dot; stale age flips the label", async () => {
    stateMock.mockResolvedValue(base({ age_seconds: 3 }));
    const { unmount } = renderPage();
    expect(await screen.findByText("412")).toBeInTheDocument();
    expect(screen.getByText(/learning live/i)).toBeInTheDocument();
    unmount();

    stateMock.mockResolvedValue(base({ age_seconds: 999 }));   // > 3 poll intervals
    renderPage();
    expect(await screen.findByText(/learning stale/i)).toBeInTheDocument();
  });
});

describe("reward composition disclosure", () => {
  // A posterior is a belief about ONE reward definition. Two workloads that differ only in the
  // composition are two different beliefs, so the surface must say which - but only when it is
  // not the default, or every card on an untouched deployment grows noise.
  it("names a non-default reward composition and stays silent on the default", async () => {
    stateMock.mockResolvedValue(base({
      workloads: [
        { sampling_key: "org-a:code", tenant: "org-a", task_type: "code",
          reward_composition: "additive",
          arms: [{ arm: "gpt-4o", alpha: 9, beta: 3, mean: 0.75, seeded_observations: 0, live_observations: 10 }] },
        { sampling_key: "org-a:code|rc=rate", tenant: "org-a", task_type: "code",
          reward_composition: "rate",
          arms: [{ arm: "gpt-4o", alpha: 4, beta: 7, mean: 4 / 11, seeded_observations: 0, live_observations: 9 }] },
      ],
    }));
    renderPage();
    expect(await screen.findByText("reward: rate")).toBeInTheDocument();
    expect(screen.queryByText("reward: additive")).not.toBeInTheDocument();
  });
});

describe("warm-start disclosure", () => {
  // A belief you cannot decompose is a belief an operator cannot argue with. An arm carrying an
  // offline prior says how much of it is offline; an arm that is pure traffic stays silent, so
  // the badge means something when it appears.
  it("badges an arm warm-started from offline data, and leaves untouched arms alone", async () => {
    stateMock.mockResolvedValue(base({
      workloads: [{
        sampling_key: "org-a:mmlu", tenant: "org-a", task_type: "mmlu",
        reward_composition: "additive",
        arms: [
          { arm: "grok-4.3", alpha: 10.3, beta: 1.7, mean: 10.3 / 12,
            seeded_observations: 10, live_observations: 0 },
          { arm: "gpt-4o", alpha: 7, beta: 13, mean: 7 / 20,
            seeded_observations: 0, live_observations: 18 },
        ],
      }],
    }));
    renderPage();
    // The legend moved behind the curves toggle when the teaching-copy work made plain scores the
    // default view, so the badge is reached rather than immediate. The claim is unchanged: an arm
    // warm-started from offline data says so, and an untouched arm stays silent.
    await screen.findByTestId("toggle-curves-mmlu");
    fireEvent.click(screen.getByTestId("toggle-curves-mmlu"));
    expect(screen.getByText("seeded 10")).toBeInTheDocument();
    expect(screen.queryByText("seeded 0")).not.toBeInTheDocument();
  });
});
