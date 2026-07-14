import { describe, it, expect, vi, beforeEach } from "vitest";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";

/**
 * Slice 2b pins — the limit editor UI + the set/effective column. Named mutations, each proven RED
 * against the built component (the reverts live in the review notes):
 *  · M-EFFECTIVE-FROM-SERVER — the column renders the server's `effective`, never a client min
 *  · M-CAP-FROM-SERVER       — the editor's caps come from the effective-read's ceiling; null → no cap
 *  · M-EDIT-NOT-DRILL        — the edit affordance stops row propagation (opens editor, doesn't navigate)
 *  · M-WINDOW-READONLY       — no editable window control renders; only the provenance badge
 *  · M-REJECT-SURFACED       — a clamp 400 renders the server's message (not a generic error)
 */

const { effMock, updateMock, cfgMock } = vi.hoisted(() => ({
  effMock: vi.fn(), updateMock: vi.fn(), cfgMock: vi.fn(),
}));
vi.mock("@/lib/hierarchy", async (orig) => {
  const actual = await orig<typeof import("@/lib/hierarchy")>();
  return { ...actual, hierarchy: { ...actual.hierarchy, effectiveLimits: effMock, updateLimits: updateMock } };
});
vi.mock("@/lib/control", () => ({ control: { effective: cfgMock } }));

import { LimitCell, EditLimitsButton } from "@/components/hierarchy/cells";
import { LimitsEditor } from "@/components/control/LimitsEditor";
import { ApiError } from "@/lib/api";
import type { EffectiveLimits } from "@/lib/hierarchy";

const view = (set: number | null, effective: number | null, ceiling: number | null, src: string | null) =>
  ({ set, effective, ceiling, ceiling_source: src });

function renderWithQC(ui: React.ReactElement) {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(<QueryClientProvider client={qc}>{ui}</QueryClientProvider>);
}

beforeEach(() => {
  vi.clearAllMocks();
  cfgMock.mockResolvedValue({ routing: [], guardrails: [], cache: [],
    budgets: [{ key: "illg.ratelimit.budget-window-millis", value: 86_400_000, source: "default", mutability: "refreshable", description: "" }] });
  updateMock.mockResolvedValue({});
});

// ── M-EFFECTIVE-FROM-SERVER ──────────────────────────────────────────────────────
describe("LimitCell reads the server's effective (M-EFFECTIVE-FROM-SERVER)", () => {
  it("parent-binds: shows set → effective with the neutral source, using the server's effective value", () => {
    const eff = { rpm: view(null, null, null, null), tpm: view(null, null, null, null),
      budget_usd: view(500, 300, 300, "org"), concurrency: view(null, null, null, null) } as EffectiveLimits;
    renderWithQC(<table><tbody><tr><td><LimitCell eff={eff} /></td></tr></tbody></table>);
    const cell = screen.getByTestId("limit-primary");
    expect(cell).toHaveTextContent("$500");   // the (dimmed) set
    expect(cell).toHaveTextContent("$300");   // the server's effective — the bound value
    expect(cell).toHaveTextContent("org");    // the binding ancestor (neutral chip)
  });

  it("inherit → shows the ancestor's effective; uncapped → an em dash, never 0", () => {
    const inherit = { rpm: view(null, null, null, null), tpm: view(null, null, null, null),
      budget_usd: view(null, 300, 300, "org"), concurrency: view(null, null, null, null) } as EffectiveLimits;
    const { rerender } = renderWithQC(<table><tbody><tr><td><LimitCell eff={inherit} /></td></tr></tbody></table>);
    expect(screen.getByTestId("limit-primary")).toHaveTextContent("inherit");
    expect(screen.getByTestId("limit-primary")).toHaveTextContent("$300");

    const uncapped = { rpm: view(null, null, null, null), tpm: view(null, null, null, null),
      budget_usd: view(null, null, null, null), concurrency: view(null, null, null, null) } as EffectiveLimits;
    rerender(<table><tbody><tr><td><LimitCell eff={uncapped} /></td></tr></tbody></table>);
    expect(screen.getByTestId("limit-primary")).toHaveTextContent("—");
    expect(screen.getByTestId("limit-primary")).not.toHaveTextContent("0");
  });
});

// ── M-EDIT-NOT-DRILL ─────────────────────────────────────────────────────────────
describe("the edit affordance opens the editor without drilling (M-EDIT-NOT-DRILL)", () => {
  it("stops row propagation — onEdit fires, the row's onClick does not", async () => {
    const onEdit = vi.fn();
    const rowClick = vi.fn();
    const user = userEvent.setup();
    render(<table><tbody><tr onClick={rowClick}><td><EditLimitsButton onEdit={onEdit} /></td></tr></tbody></table>);
    await user.click(screen.getByTestId("edit-limits"));
    expect(onEdit).toHaveBeenCalledTimes(1);
    expect(rowClick).not.toHaveBeenCalled();   // stopPropagation kept the drill from firing
  });
});

// ── M-CAP-FROM-SERVER + M-WINDOW-READONLY ────────────────────────────────────────
describe("the editor reads caps from the effective-read (M-CAP-FROM-SERVER) + window read-only (M-WINDOW-READONLY)", () => {
  const eff = { rpm: view(100, 100, 1000, "global"), tpm: view(null, null, null, null),
    budget_usd: view(200, 200, 300, "org"), concurrency: view(null, null, null, null) } as EffectiveLimits;

  it("shows the server ceiling per field; a null ceiling shows no cap (not ≤0/≤∞); window is a read-only badge", async () => {
    effMock.mockResolvedValue(eff);
    renderWithQC(<LimitsEditor level="app" id="a1" name="Billing" onClose={vi.fn()} />);

    // caps come from the server's ceiling + source
    expect(await screen.findByText("≤ 1,000 (global)")).toBeInTheDocument();   // rpm
    expect(screen.getByText("≤ $300 (org)")).toBeInTheDocument();              // budget
    // a metric with a null ceiling shows NO cap — never "≤ 0" / "≤ ∞"
    const caps = screen.getAllByText(/no cap/);
    expect(caps.length).toBeGreaterThanOrEqual(2);   // tpm + concurrency
    expect(screen.queryByText(/≤\s*0\b/)).toBeNull();
    expect(screen.queryByText(/∞/)).toBeNull();

    // M-WINDOW-READONLY: a provenance badge, not an editable control
    expect(screen.getByTestId("window-readonly")).toBeInTheDocument();
    expect(screen.queryByLabelText("Budget window")).toBeNull();
  });

  it("the key level omits the window field entirely", async () => {
    effMock.mockResolvedValue(eff);
    renderWithQC(<LimitsEditor level="key" id="k1" name="sk-…" onClose={vi.fn()} />);
    expect(await screen.findByLabelText("Budget (USD)")).toBeInTheDocument();
    expect(screen.queryByTestId("window-readonly")).toBeNull();
  });
});

// ── M-REJECT-SURFACED ────────────────────────────────────────────────────────────
describe("a clamp 400 surfaces the server's message (M-REJECT-SURFACED)", () => {
  it("renders the exact message from the 400 (anchored), never a generic error", async () => {
    const eff = { rpm: view(null, null, null, null), tpm: view(null, null, null, null),
      budget_usd: view(500, 300, 300, "org"), concurrency: view(null, null, null, null) } as EffectiveLimits;
    effMock.mockResolvedValue(eff);
    updateMock.mockRejectedValue(new ApiError(400,
      "app Billing budget $500 exceeds the effective ceiling $300 (org Acme)", "invalid_request_error", null));
    const user = userEvent.setup();
    renderWithQC(<LimitsEditor level="app" id="a1" name="Billing" onClose={vi.fn()} />);

    await user.click(await screen.findByTestId("save-limits"));
    expect(await screen.findByText(/exceeds the effective ceiling \$300 \(org Acme\)/)).toBeInTheDocument();
  });
});
