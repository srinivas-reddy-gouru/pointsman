/**
 * P6a — the decision feed (Observe › Learning) + the RewardCell honesty primitive. Pins:
 *  · M-REWARD-PENDING-NOT-ZERO (FE half): a null/unsettled reward renders "—" + "pending", NEVER a 0; a
 *    settled 0 renders "0.00" + "failed" (danger); a value renders its bar. Mutation: render 0.00 for a
 *    pending reward → red.
 *  · M-DISCLOSE-WHEN-SAMPLED: a sample_rate < 1 and a dropped_total > 0 surface as banners. Mutation: hide
 *    the disclosures block → red.
 *  · M-LEARNING-EMPTY: a zero-row feed renders the designed "nothing to learn from yet" empty state, not an
 *    empty table. Mutation: fall through to the table → red.
 *  · the drawer opens on row click and shows both whys.
 */
import { describe, expect, it, vi, beforeEach } from "vitest";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import type { Me } from "@/lib/api";
import type { Decision, DecisionPage } from "@/lib/decisions";
import { RewardCell } from "@/components/observe/reward";

const { mockAuth, listMock, detailMock } = vi.hoisted(() => ({
  mockAuth: { me: null as Me | null },
  listMock: vi.fn(), detailMock:vi.fn(),
}));
vi.mock("@/auth/AuthContext", () => ({ useAuth: () => ({ status: "authenticated", me: mockAuth.me }) }));
vi.mock("@/lib/decisions", async (orig) => ({
  ...(await orig<typeof import("@/lib/decisions")>()),   // keep betaMean + types
  decisions: { list: listMock, detail:detailMock },
}));

import Learning from "@/pages/observe/Learning";

const ADMIN: Me = { accountId: "a", username: "admin", role: "ADMIN", orgId: null, workspaces: [] };

function decision(over: Partial<Decision>): Decision {
  return {
    decision_id: "d-1", ts: "2026-07-18T14:32:07Z", tenant: "org-a", task_type: "code",
    strategy: "bandit", provenance: "posterior", action: "claude-sonnet-4-6",
    served_arm: null, candidates: null, candidate_count: 3, propensity: null,
    // The shape DecisionLogger.logBandit actually writes: an object keyed by arm id, whose values
    // are ThompsonSampling.Beta records. The old fixture used an array the server never sends,
    // which is why this suite stayed green through the crash - see posteriors.test.tsx.
    posteriors: { "claude-sonnet-4-6": { alpha: 28, beta: 7 }, "gpt-4o": { alpha: 6, beta: 11 } },
    params_version: 412, reward: 0.81, latency_ms: 900, cost_usd: 0.01, feedback_score: null,
    reward_at: "2026-07-18T14:33:00Z", reward_components: { latency: 0.9, cost: 0.4 },
    weights: { latency: 0.3, cost: 0.2 }, ...over,
  };
}
function page(items: Decision[], disc = { sample_rate: 1, dropped_total: 0 }): DecisionPage {
  return { items, page: 0, size: 25, total_items: items.length, total_pages: items.length ? 1 : 0, disclosures: disc };
}

function renderPage() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}>
      <MemoryRouter><Learning /></MemoryRouter>
    </QueryClientProvider>,
  );
}

beforeEach(() => {
  listMock.mockReset();detailMock.mockReset();detailMock.mockImplementation(async()=> (await listMock()).items[0]);
  mockAuth.me = ADMIN;
});

// ── M-REWARD-PENDING-NOT-ZERO (the unit) ──────────────────────────────────────────

describe("RewardCell - pending is never zero", () => {
  it("a null reward renders '-' + pending, never a 0", () => {
    render(<RewardCell reward={null} settled={false} />);
    expect(screen.getByText("-")).toBeInTheDocument();
    expect(screen.getByText("pending")).toBeInTheDocument();
    expect(screen.queryByText("0.00")).toBeNull();
  });

  it("an unsettled reward (reward_at null) is pending even if a value is present", () => {
    render(<RewardCell reward={0} settled={false} />);
    expect(screen.getByText("pending")).toBeInTheDocument();
    expect(screen.queryByText("failed")).toBeNull();
  });

  it("a settled 0 renders '0.00' + failed (a genuine settled failure)", () => {
    render(<RewardCell reward={0} settled={true} />);
    expect(screen.getByText("0.00")).toBeInTheDocument();
    expect(screen.getByText("failed")).toBeInTheDocument();
  });

  it("a settled value renders the number", () => {
    render(<RewardCell reward={0.81} settled={true} />);
    expect(screen.getByText("0.81")).toBeInTheDocument();
  });
});

// ── the page ───────────────────────────────────────────────────────────────────────

describe("Learning feed", () => {
  it("M-DISCLOSE-WHEN-SAMPLED: a sample rate < 1 and drops surface as banners", async () => {
    listMock.mockResolvedValue(page([decision({})], { sample_rate: 0.25, dropped_total: 12 }));
    renderPage();
    expect(await screen.findByText(/25% sample/i)).toBeInTheDocument();
    expect(screen.getByText(/12 decisions dropped/i)).toBeInTheDocument();
  });

  it("no banner clutter when fully sampled with zero drops (except the async-reward note)", async () => {
    listMock.mockResolvedValue(page([decision({})]));
    renderPage();
    await screen.findByText("claude-sonnet-4-6");
    expect(screen.queryByText(/sample/i)).toBeNull();
    expect(screen.queryByText(/dropped/i)).toBeNull();
  });

  it("M-LEARNING-EMPTY: a zero-row feed shows the empty state, not a table", async () => {
    listMock.mockResolvedValue(page([]));
    renderPage();
    expect(await screen.findByText(/Nothing to learn from yet/i)).toBeInTheDocument();
  });

  it("a pending row in the feed shows pending, never a fabricated 0", async () => {
    listMock.mockResolvedValue(page([decision({ decision_id: "d-p", reward: null, reward_at: null, reward_components: null, weights: null })]));
    renderPage();
    await screen.findByText("claude-sonnet-4-6");
    expect(screen.getByText("pending")).toBeInTheDocument();
  });

  it("a re-routed row shows the SERVED arm with the pick beside it, never the pick alone", async () => {
    // The decision-log honesty fix's UI half: when a rule elimination or failure walked the
    // ladder, action (the pick) did not serve - showing it alone re-creates the overstated
    // share this column was fixed to stop.
    listMock.mockResolvedValue(page([decision({ served_arm: "gpt-4o" })]));
    renderPage();
    await screen.findByText("gpt-4o");
    expect(screen.getByText(/picked claude-sonnet-4-6/)).toBeInTheDocument();
  });

  it("clicking a row opens the detail with both whys", async () => {
    listMock.mockResolvedValue(page([decision({})]));
    renderPage();
    await userEvent.click(await screen.findByText("claude-sonnet-4-6"));
    expect(await screen.findByText("Why this model")).toBeInTheDocument();
    expect(screen.getByText("Why this reward")).toBeInTheDocument();
  });
});

it("loads posterior payloads only after opening a row and bounds 2000 recorded arms",async()=>{
  const row=decision({posteriors:null,candidates:null,reward_components:null,weights:null,candidate_count:null});
  listMock.mockResolvedValue(page([row]));
  detailMock.mockResolvedValue({...row,posteriors:Object.fromEntries(Array.from({length:2000},(_,i)=>[`arm-${String(i).padStart(4,"0")}`,{alpha:9,beta:1}]))});
  renderPage();await screen.findByText(row.action);expect(detailMock).not.toHaveBeenCalled();
  await userEvent.click(screen.getByText(row.action));
  await screen.findByText("arm-0000");expect(detailMock).toHaveBeenCalledWith(row.decision_id);
  expect(screen.queryByText("arm-1999")).not.toBeInTheDocument();
  await userEvent.type(screen.getByRole("searchbox",{name:"Search recorded decision arms"}),"1999");
  expect(screen.getByText("arm-1999")).toBeInTheDocument();
});
