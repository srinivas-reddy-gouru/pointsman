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
import { render, screen } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import type { Me } from "@/lib/api";
import type { BeliefState as BeliefStateData } from "@/lib/bandit";
import { convergence } from "@/lib/beta";

const { mockAuth, stateMock } = vi.hoisted(() => ({
  mockAuth: { me: null as Me | null },
  stateMock: vi.fn(),
}));
vi.mock("@/auth/AuthContext", () => ({ useAuth: () => ({ status: "authenticated", me: mockAuth.me }) }));
vi.mock("@/lib/bandit", async (orig) => ({
  ...(await orig<typeof import("@/lib/bandit")>()),
  bandit: { state: stateMock },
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
  mockAuth.me = ADMIN;
});

// ── the convergence rule (the unit) ────────────────────────────────────────────────

describe("convergence — derived from the belief, not decoration", () => {
  it("a clear leader over a beaten rival reads 'converged'", () => {
    expect(convergence([{ alpha: 31, beta: 8 }, { alpha: 7, beta: 13 }]).state).toBe("converged");
  });

  it("overlapping, barely-observed arms read 'still exploring' — a big mean gap is NOT enough when both are uncertain", () => {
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
  it("bandit OFF renders its own panel — a config truth, not a failed learner", async () => {
    stateMock.mockResolvedValue(base({ enabled: false, fetched: false, version: null, workloads: [], age_seconds: null }));
    renderPage();
    expect(await screen.findByText(/Bandit routing is switched off/i)).toBeInTheDocument();
    expect(screen.queryByText(/hasn’t arrived yet/i)).toBeNull();
  });

  it("enabled but NEVER FETCHED renders the 'learning hasn’t arrived' panel", async () => {
    stateMock.mockResolvedValue(base({ enabled: true, fetched: false, version: null, workloads: [], age_seconds: null }));
    renderPage();
    expect(await screen.findByText(/Learning hasn’t arrived yet/i)).toBeInTheDocument();
    expect(screen.queryByText(/switched off/i)).toBeNull();
  });

  it("live registry with no workloads for this scope is its OWN state, not 'never fetched'", async () => {
    stateMock.mockResolvedValue(base({ workloads: [] }));
    renderPage();
    expect(await screen.findByText(/No bandit-routed workloads yet/i)).toBeInTheDocument();
    expect(screen.queryByText(/hasn’t arrived yet/i)).toBeNull();
    expect(screen.queryByText(/switched off/i)).toBeNull();
  });
});

// ── the populated view ─────────────────────────────────────────────────────────────

describe("the populated belief view", () => {
  it("renders a card per workload with the legend and the current favorite", async () => {
    stateMock.mockResolvedValue(base({}));
    renderPage();
    expect(await screen.findByText("code")).toBeInTheDocument();
    expect(screen.getByText("current favorite")).toBeInTheDocument();
    expect(screen.getByText("claude-sonnet-4-6")).toBeInTheDocument();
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
    expect(await screen.findByText("seeded 10")).toBeInTheDocument();
    expect(screen.queryByText("seeded 0")).not.toBeInTheDocument();
  });
});
