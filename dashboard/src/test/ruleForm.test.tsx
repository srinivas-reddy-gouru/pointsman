import { describe, it, expect, vi, beforeEach } from "vitest";
import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";

/**
 * The rules-become-sayable pins - the clause form and its unwritability discipline. Named
 * mutations, each proven RED against the built component:
 *  - M-GOVERNS-CARRIED  - Governs offers only attributes a request carries (the model, today);
 *                         add an endpoint option -> red
 *  - M-THROTTLE-SPEND   - "slow down" cannot be offered for spend (every spend period is a
 *                         calendar one, and a budget has no refill until its boundary); offer
 *                         it -> red
 *  - M-SESSION-SHAPE    - "each agent session" writes counting by credential AND session,
 *                         never session alone; write the bare shape -> red
 *  - M-REQUIRED-FIELDS  - "stop the session" demands its duration and "fall back" its target
 *                         before save enables; enable save without them -> red
 *  - M-STEER            - a same-shape 409 lands the user on the existing rule's editor, not
 *                         on an error; render it as a failure -> red
 *  - M-INHERITED-NO-EDIT - an inherited rule offers NO edit or delete affordance at all,
 *                         rather than one that refuses; offer one -> red
 */

const { listMock, createMock, updateMock, removeMock, modelsMock } = vi.hoisted(() => ({
  listMock: vi.fn(), createMock: vi.fn(), updateMock: vi.fn(), removeMock: vi.fn(),
  modelsMock: vi.fn(),
}));
vi.mock("@/lib/rules", async (orig) => {
  const actual = await orig<typeof import("@/lib/rules")>();
  return { ...actual, rules: { page: async () => { const items = await listMock(); return { items, total: items.length, references: [] }; }, list: listMock, create: createMock, update: updateMock, remove: removeMock } };
});
vi.mock("@/lib/registry", async (orig) => {
  const actual = await orig<typeof import("@/lib/registry")>();
  return { ...actual, models: { ...actual.models, list: modelsMock } };
});

vi.mock("@/lib/catalog", async orig => ({ ...(await orig<typeof import("@/lib/catalog")>()), catalogPage: async () => { const rows = await modelsMock(); return { items: rows.map((m: { model_id: string }) => ({ id:m.model_id,object:"model",created:0 })),total:rows.length }; } }));

import { RulesSection } from "@/components/control/RulesSection";
import { ApiError } from "@/lib/api";
import type { LimitRule } from "@/lib/rules";

const W_MONTH = { kind: "calendar" as const, count: 1, unit: "month", anchor_zone: "UTC", anchor_reset_time: "00:00", anchor_day: 1 };

let seq = 0;
const rule = (over: Partial<LimitRule>): LimitRule => ({
  id: over.id ?? `r-${seq++}`,
  applies_when: {}, count_by: [], amount: "cost", budget: 100,
  window: W_MONTH, action: "block", inherited: false, ...over,
});

const model = (m: string) => ({ id: m, provider_name: "p", model_id: m, aliases: null, input_per1k: 1, output_per1k: 1 });

function renderSection() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}>
      <RulesSection level="org" id="org-1" />
    </QueryClientProvider>,
  );
}

async function openForm() {
  await userEvent.click(await screen.findByRole("button", { name: "Add rule" }));
  return screen.getByTestId("rule-form");
}

beforeEach(() => {
  vi.clearAllMocks();
  listMock.mockResolvedValue([]);
  modelsMock.mockResolvedValue([model("the-expensive-model"), model("m-economy")]);
  createMock.mockResolvedValue({});
  updateMock.mockResolvedValue({});
});

describe("the persona's sentences can be SAID through the form", () => {
  it("a monthly budget: everything here, spend, everyone, 4000 per calendar month, refuse", async () => {
    renderSection();
    await openForm();
    await userEvent.type(screen.getByLabelText("Up to"), "4000");
    await userEvent.click(screen.getByRole("button", { name: "Add rule" }));
    expect(createMock).toHaveBeenCalledWith("org", "org-1", {
      applies_when: {}, count_by: [], amount: "cost", budget: 4000,
      window: W_MONTH, action: "block", action_duration_seconds: null, degrade_to: null,
    });
  });

  it("its warning at 3000: same shape, warn", async () => {
    renderSection();
    await openForm();
    await userEvent.type(screen.getByLabelText("Up to"), "3000");
    await userEvent.selectOptions(screen.getByLabelText("Then"), "warn");
    await userEvent.click(screen.getByRole("button", { name: "Add rule" }));
    expect(createMock).toHaveBeenCalledWith("org", "org-1",
      expect.objectContaining({ action: "warn", budget: 3000, amount: "cost" }));
  });

  it("each person, 300 per calendar day", async () => {
    renderSection();
    await openForm();
    await userEvent.selectOptions(screen.getByLabelText("Per"), "principal");
    await userEvent.selectOptions(screen.getByLabelText("Period"), "day");
    await userEvent.type(screen.getByLabelText("Up to"), "300");
    await userEvent.click(screen.getByRole("button", { name: "Add rule" }));
    expect(createMock).toHaveBeenCalledWith("org", "org-1", expect.objectContaining({
      count_by: ["principal"], budget: 300,
      window: expect.objectContaining({ kind: "calendar", unit: "day" }),
    }));
  });

  it("traffic to the expensive model, 500 per calendar month", async () => {
    renderSection();
    await openForm();
    await userEvent.selectOptions(screen.getByLabelText("Governs"), "model");
    await userEvent.selectOptions(await screen.findByLabelText("Governed model"), "the-expensive-model");
    await userEvent.type(screen.getByLabelText("Up to"), "500");
    await userEvent.click(screen.getByRole("button", { name: "Add rule" }));
    expect(createMock).toHaveBeenCalledWith("org", "org-1", expect.objectContaining({
      applies_when: { model: "the-expensive-model" }, budget: 500,
    }));
  });

  it("each agent session, 5 dollars, then stops for 10 minutes - WRITING THE HONEST SHAPE (M-SESSION-SHAPE)", async () => {
    renderSection();
    await openForm();
    await userEvent.selectOptions(screen.getByLabelText("Per"), "session");
    await userEvent.type(screen.getByLabelText("Up to"), "5");
    await userEvent.selectOptions(screen.getByLabelText("Then"), "halt_session");
    await userEvent.type(screen.getByLabelText("Halt minutes"), "10");
    await userEvent.click(screen.getByRole("button", { name: "Add rule" }));
    expect(createMock).toHaveBeenCalledWith("org", "org-1", expect.objectContaining({
      count_by: ["credential", "session"],   // never session alone - callers choose their values
      action: "halt_session", action_duration_seconds: 600, budget: 5,
    }));
  });
});

describe("refusals are UNWRITABLE, not reported", () => {
  it("Governs has no endpoint option (M-GOVERNS-CARRIED)", async () => {
    renderSection();
    await openForm();
    const governs = screen.getByLabelText("Governs") as HTMLSelectElement;
    const values = Array.from(governs.options).map((o) => o.value);
    expect(values).toEqual(["scope", "model"]);
    expect(values).not.toContain("endpoint");
  });

  it("slow down is not offered for spend (M-THROTTLE-SPEND)", async () => {
    renderSection();
    await openForm();
    // counts defaults to spend: every period is calendar, so throttle is absent
    const then = screen.getByLabelText("Then") as HTMLSelectElement;
    expect(Array.from(then.options).map((o) => o.value)).not.toContain("throttle");
    // for requests it returns
    await userEvent.selectOptions(screen.getByLabelText("Counts"), "requests");
    expect(Array.from((screen.getByLabelText("Then") as HTMLSelectElement).options)
      .map((o) => o.value)).toContain("throttle");
  });

  it("stop-the-session demands its duration and fall-back its target (M-REQUIRED-FIELDS)", async () => {
    renderSection();
    await openForm();
    await userEvent.type(screen.getByLabelText("Up to"), "5");
    await userEvent.selectOptions(screen.getByLabelText("Then"), "halt_session");
    const save = () => screen.getByRole("button", { name: "Add rule" }) as HTMLButtonElement;
    expect(save().disabled).toBe(true);
    await userEvent.type(screen.getByLabelText("Halt minutes"), "10");
    expect(save().disabled).toBe(false);

    await userEvent.selectOptions(screen.getByLabelText("Then"), "degrade");
    expect(save().disabled).toBe(true);
    await userEvent.selectOptions(screen.getByLabelText("Fallback model"), "m-economy");
    expect(save().disabled).toBe(false);
  });
});

describe("the steer (M-STEER)", () => {
  it("a same-shape 409 lands the user on the existing rule's editor", async () => {
    const existing = rule({ id: "11111111-2222-3333-4444-555555555555", budget: 4000 });
    listMock.mockResolvedValue([existing]);
    createMock.mockRejectedValue(new ApiError(409, "a rule with this exact shape already exists "
      + "at this scope (rule 11111111-2222-3333-4444-555555555555, value 4000) - same-shape "
      + "rules compose, so edit that rule rather than adding a second number", "conflict", null));
    renderSection();
    await openForm();
    await userEvent.type(screen.getByLabelText("Up to"), "5000");
    await userEvent.click(screen.getByRole("button", { name: "Add rule" }));

    // no failure shown; the EXISTING rule's clause form is open, its number prefilled
    const form = await screen.findByTestId("rule-form");
    expect((within(form).getByLabelText("Up to") as HTMLInputElement).value).toBe("4000");
    expect(within(form).getByTestId("rf-governs-locked")).toBeInTheDocument();
  });
});

describe("inherited rules (M-INHERITED-NO-EDIT)", () => {
  it("offer no edit or delete affordance at all", async () => {
    listMock.mockResolvedValue([
      rule({ id: "local-1", budget: 500 }),
      rule({ id: "parent-1", budget: 4000, inherited: true, from: "org" }),
    ]);
    renderSection();
    const inherited = await screen.findByTestId("inherited-rules");
    expect(within(inherited).queryByRole("button", { name: /Edit/ })).not.toBeInTheDocument();
    expect(within(inherited).queryByRole("button", { name: /Delete/ })).not.toBeInTheDocument();
    // while the local rule has both
    const local = screen.getByTestId("local-rules");
    expect(within(local).getByRole("button", { name: "Edit" })).toBeInTheDocument();
    expect(within(local).getByRole("button", { name: "Delete" })).toBeInTheDocument();
  });
});

describe("a folded pair edits as its two rules", () => {
  it("Edit and Edit warning open the two underlying clause forms, shape locked", async () => {
    listMock.mockResolvedValue([
      rule({ id: "block-1", budget: 4000 }),
      rule({ id: "warn-1", action: "warn", budget: 3000 }),
    ]);
    renderSection();
    await screen.findByText(/warning at \$3,000/);

    await userEvent.click(screen.getByRole("button", { name: "Edit warning" }));
    const form = screen.getByTestId("rule-form");
    expect((within(form).getByLabelText("Up to") as HTMLInputElement).value).toBe("3000");
    // the shape is locked on edit: no Governs select, static text instead
    expect(within(form).queryByLabelText("Governs")).not.toBeInTheDocument();
    expect(within(form).getByTestId("rf-governs-locked")).toBeInTheDocument();
  });
});
