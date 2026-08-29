/**
 * Slice 3b — Budget usage (the flat ops view) + the UtilizationBar. Pins:
 *  · M-BAR-NO-FAKE-ZERO: uncapped renders NO bar (a "no budget" chip, no track); a missing rollup row renders
 *    "—" (unknown) or "$0 · no spend" (genuine zero) — never a fabricated 0% bar. Mutation: render a 0% track
 *    for uncapped/missing → red.
 *  · M-OPS-DRILL: clicking a row drills to where that entity's budget is edited (route push). Mutation: drop
 *    onRowClick → red.
 *  · M-OPS-SWITCH: the entity-type switcher + filter chips drive the query (and reset the page).
 */
import { describe, expect, it, vi, beforeEach } from "vitest";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import type { Me } from "@/lib/api";
import type { OpsSpendPage, OpsSpendRow } from "@/lib/ops";
import { UtilizationBar } from "@/components/hierarchy/UtilizationBar";

const { navSpy, mockAuth, spendMock } = vi.hoisted(() => ({
  navSpy: vi.fn(),
  mockAuth: { me: null as Me | null },
  spendMock: vi.fn(),
}));
vi.mock("react-router-dom", async (orig) => ({
  ...(await orig<typeof import("react-router-dom")>()),
  useNavigate: () => navSpy,
}));
vi.mock("@/auth/AuthContext", () => ({ useAuth: () => ({ status: "authenticated", me: mockAuth.me }) }));
vi.mock("@/lib/ops", async (orig) => ({
  ...(await orig<typeof import("@/lib/ops")>()),   // keep drillTo (real logic under test)
  ops: { spend: spendMock },
}));

import BudgetUsage from "@/pages/observe/BudgetUsage";

const ADMIN: Me = { accountId: "a", username: "admin", role: "ADMIN", orgId: null, workspaces: [] };

function row(over: Partial<OpsSpendRow>): OpsSpendRow {
  return {
    entity_type: "KEY", entity_id: "5eaaa49b-0000-0000-0000-000000000001", name: "billing-prod",
    org_id: "org-a", org_name: "Acme", app_id: "app-1", user_id: null,
    spend_usd: 340, effective_usd: 300, utilization: 1.133, ...over,
  };
}
function page(items: OpsSpendRow[]): OpsSpendPage {
  return { items, page: 0, size: 25, total_items: items.length, total_pages: 1, rollup_as_of: "2026-07-15T15:42:00Z" };
}

function renderPage() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}>
      <MemoryRouter><BudgetUsage /></MemoryRouter>
    </QueryClientProvider>,
  );
}

beforeEach(() => {
  navSpy.mockReset();
  spendMock.mockReset();
  mockAuth.me = ADMIN;
});

// ── M-BAR-NO-FAKE-ZERO (the UtilizationBar unit) ──────────────────────────────────

describe("UtilizationBar - no fake zeros", () => {
  it("uncapped (effective null) renders NO bar - a 'no budget' chip, never a track", () => {
    const { container } = render(<UtilizationBar spend={92} effective={null} utilization={null} />);
    expect(screen.getByTestId("util-uncapped")).toHaveTextContent("no budget");
    // the honest-negative: no under/near/over track element exists
    expect(container.querySelector('[data-testid^="util-under"],[data-testid="util-near"],[data-testid="util-over"]')).toBeNull();
    expect(screen.queryByText("0%")).toBeNull();
  });

  it("missing rollup + job never ran renders '-', never a 0% bar", () => {
    render(<UtilizationBar spend={0} effective={300} hasRollup={false} jobRan={false} />);
    expect(screen.getByTestId("util-unknown")).toHaveTextContent("-");
    expect(screen.queryByText("0%")).toBeNull();
  });

  it("missing rollup + job ran renders a genuine '$0 | no spend'", () => {
    render(<UtilizationBar spend={0} effective={300} hasRollup={false} jobRan={true} />);
    expect(screen.getByTestId("util-zero")).toHaveTextContent("no spend");
  });

  it("a real $0-spend rollup row renders the under bar at 0% (NOT the no-row state)", () => {
    render(<UtilizationBar spend={0} effective={300} utilization={0} />);
    expect(screen.getByTestId("util-under")).toHaveTextContent("0%");
  });

  it("over (>=100%) is danger-toned and carries the two-cause help; never the concurrency cause", () => {
    render(<UtilizationBar spend={340} effective={300} utilization={1.133} />);
    const bar = screen.getByTestId("util-over");
    expect(bar).toHaveTextContent("113%");
    expect(bar.getAttribute("title")).toMatch(/tightened below it|exceeded the pre-call estimate/);
    expect(bar.getAttribute("title")).not.toMatch(/concurrent/i);
  });

  it("near (>=80%) is warn-toned", () => {
    render(<UtilizationBar spend={258} effective={300} utilization={0.86} />);
    expect(screen.getByTestId("util-near")).toHaveTextContent("86%");
  });
});

// ── the page: drill + switcher ────────────────────────────────────────────────────

describe("Budget usage page", () => {
  it("M-OPS-DRILL: clicking a key row drills to its app's keys leaf (the Observe -> Control bridge)", async () => {
    spendMock.mockResolvedValue(page([row({})]));
    renderPage();
    const cell = await screen.findByText("billing-prod");
    await userEvent.click(cell);
    expect(navSpy).toHaveBeenCalledWith("/admin-area/orgs/org-a/apps/app-1/keys");
  });

  it("M-OPS-SWITCH: switching entity type re-queries with the new type", async () => {
    spendMock.mockResolvedValue(page([row({})]));
    renderPage();
    await screen.findByText("billing-prod");
    await userEvent.click(screen.getByRole("button", { name: "Organizations" }));
    expect(spendMock).toHaveBeenCalledWith(expect.objectContaining({ entity_type: "ORG" }));
  });

  it("renders the empty state (not a table of zeros) when the rollup is empty", async () => {
    spendMock.mockResolvedValue({ ...page([]), rollup_as_of: null });
    renderPage();
    expect(await screen.findByText(/No spend data yet/i)).toBeInTheDocument();
  });

  it("shows the freshness chip from rollup_as_of", async () => {
    spendMock.mockResolvedValue(page([row({})]));
    renderPage();
    expect(await screen.findByText(/as of/i)).toBeInTheDocument();
  });
});
