import { describe, it, expect, vi, beforeEach } from "vitest";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";

/**
 * The rules-become-readable pins - the read-only section beneath the boxes. Named mutations,
 * each proven RED against the built component:
 *  - M-ONE-SENTENCE   - a warn and a block satisfying the exact predicate render as ONE
 *                       sentence; render them separately -> red
 *  - M-PAIR-FROM-SERVER - the composure line uses the server's composes_with, both numbers
 *                       shown with the binding one clear; drop the line -> red
 *  - M-INHERITED-SEPARATED - inherited stacking rules sit in their own marked section; merge
 *                       them into the local list -> red
 *  - M-FOLDED         - many projected pinned rules render as a collapsed summary, not a wall
 *                       of sentences; list them flat -> red
 */

const { listMock } = vi.hoisted(() => ({ listMock: vi.fn() }));
vi.mock("@/lib/rules", async (orig) => {
  const actual = await orig<typeof import("@/lib/rules")>();
  return { ...actual, rules: { page: async () => { const items = await listMock(); return { items, total: items.length, references: [] }; }, list: listMock } };
});

import { RulesSection } from "@/components/control/RulesSection";
import type { LimitRule } from "@/lib/rules";

const W_MONTH = { kind: "calendar" as const, count: 1, unit: "month", anchor_zone: "UTC", anchor_reset_time: "00:00", anchor_day: 1 };
const W_DAY = { kind: "calendar" as const, count: 1, unit: "day", anchor_zone: "UTC", anchor_reset_time: "00:00", anchor_day: null };

let seq = 0;
const rule = (over: Partial<LimitRule>): LimitRule => ({
  id: over.id ?? `r-${seq++}`,
  applies_when: {}, count_by: [], amount: "cost", budget: 100,
  window: W_MONTH, action: "block", inherited: false, ...over,
});

function renderSection() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}>
      <RulesSection level="org" id="org-1" />
    </QueryClientProvider>,
  );
}

beforeEach(() => vi.clearAllMocks());

describe("the warn fold (M-ONE-SENTENCE)", () => {
  it("a predicate-satisfying warn and block are ONE sentence; a near-miss is TWO", async () => {
    listMock.mockResolvedValue([
      rule({ id: "block", budget: 4000 }),
      rule({ id: "warn", action: "warn", budget: 3000 }),
      // the near-miss: same numbers, different window - must NOT half-collapse
      rule({ id: "block2", budget: 4000, window: W_DAY }),
      rule({ id: "warn2", action: "warn", budget: 3000, window: { ...W_DAY, unit: "week", anchor_day: 1 } }),
    ]);
    renderSection();

    expect(await screen.findByText(
      "This organization may spend $4,000 per calendar month, warning at $3,000.",
    )).toBeInTheDocument();
    // the near-miss pair renders as two ordinary sentences
    expect(screen.getByText("This organization may spend $4,000 per day.")).toBeInTheDocument();
    expect(screen.getByText(
      "This organization may spend $3,000 per calendar week, warning only.",
    )).toBeInTheDocument();
  });
});

describe("the composure pair (M-PAIR-FROM-SERVER)", () => {
  it("a local rule with a composable ancestor shows both numbers with the binding one clear", async () => {
    listMock.mockResolvedValue([
      rule({ id: "mine", count_by: ["principal"], budget: 300, window: W_DAY, composes_with: "theirs" }),
      rule({ id: "theirs", count_by: ["principal"], budget: 1000, window: W_DAY, inherited: true, from: "org" }),
    ]);
    renderSection();

    expect(await screen.findByText("Each person may spend $300 per day.")).toBeInTheDocument();
    const pair = screen.getByTestId("composes-mine");
    expect(pair.textContent).toContain("allows $1,000 per day");
    expect(pair.textContent).toContain("your $300 applies");
  });
});

describe("inherited stacking rules (M-INHERITED-SEPARATED)", () => {
  it("sit in their own section, marked with the scope they come from", async () => {
    listMock.mockResolvedValue([
      rule({ id: "local", budget: 500 }),
      rule({ id: "parent-total", budget: 4000, inherited: true, from: "org" }),
    ]);
    renderSection();

    const inherited = await screen.findByTestId("inherited-rules");
    expect(inherited.textContent).toContain("may spend $4,000 per calendar month");
    expect(inherited.textContent).toContain("(from the organization)");
    expect(inherited.textContent).toContain("not editable here");
    // and the local list does NOT contain the parent's sentence
    expect(screen.getByTestId("local-rules").textContent).not.toContain("$4,000");
  });
});

describe("the projected pinned rules (M-FOLDED)", () => {
  it("many per-person rules render folded with counts, and expand on demand", async () => {
    const pinned = Array.from({ length: 6 }, (_, i) =>
      rule({
        id: `u-${i}`,
        applies_when: { principal: `principal-${i % 3}-uuid-long-value` },
        count_by: ["principal"], budget: 25, window: W_DAY,
      }));
    listMock.mockResolvedValue([rule({ id: "general", budget: 4000 }), ...pinned]);
    renderSection();

    const fold = await screen.findByTestId("local-per-user");
    expect(fold.textContent).toContain("6 per-user rules across 3 users");
    // folded: no pinned sentence visible as a wall of text
    expect(screen.queryByText(/User principa/)).not.toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: /Show 6 per-user rules/ }));
    expect(screen.getAllByText(/User principa/).length).toBe(6);
  });
});

describe("the page's two statements", () => {
  it("says nothing is ordered, and that config-derived limits are elsewhere", async () => {
    listMock.mockResolvedValue([rule({ budget: 10 })]);
    renderSection();
    expect(await screen.findByText(
      "All rules apply together; this list has no order of precedence.",
    )).toBeInTheDocument();
    expect(screen.getByText("More specific rules"))
      .toBeInTheDocument();   // the split's other half: totals above, qualified below
    expect(screen.getByText(
      "Platform and default-key limits come from configuration and are not listed here.",
    )).toBeInTheDocument();
  });
});
