/**
 * UX-4b — the descriptor-driven param editor. Pins:
 *  · M-DESCRIPTOR-DRIVEN (the review's focus): a param NO code in this repo's FE mentions by
 *    name renders the right control purely from its descriptor — the surface cannot freeze the
 *    way the old teaching map did. Mutation: key any rendering decision by param name → red.
 *  · M-BOOT-AFFORDANCE: a boot param renders ZERO affordance — read-only value, restart badge,
 *    the boot note; no input exists. Mutation: render boot as editable → red.
 *  · M-SECRET-STATE: a secret renders state-not-value — "set"/"not set" from `present`, a
 *    write-only replace field that starts empty; no control ever holds a credential value.
 *  · M-REJECTION-VERBATIM + call-count: an out-of-range value IS SENT (exactly one PUT — the
 *    editor never pre-adjudicates) and the server's message renders verbatim.
 *  · unruled renders its disclosure line; a stored param with NO descriptor renders read-only.
 *  · members come from the SERVER: chips are exactly the declared members, server casing.
 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import type { Me } from "@/lib/api";
import type { GuardrailHealthResponse } from "@/lib/guardrailHealth";

const { mockAuth, effectiveMock, healthMock, updateMock } = vi.hoisted(() => ({
  mockAuth: { me: null as Me | null },
  effectiveMock: vi.fn(),
  healthMock: vi.fn(),
  updateMock: vi.fn(),
}));
vi.mock("@/auth/AuthContext", () => ({ useAuth: () => ({ status: "authenticated", me: mockAuth.me }) }));
vi.mock("@/lib/control", async (orig) => ({
  ...(await orig<typeof import("@/lib/control")>()),
  control: { effective: effectiveMock, updateGuardrail: updateMock },
}));
vi.mock("@/lib/guardrailHealth", async (orig) => ({
  ...(await orig<typeof import("@/lib/guardrailHealth")>()),
  guardrailHealth: { get: healthMock },
}));

import ControlGuardrails from "@/pages/control/Guardrails";

const ADMIN: Me = { accountId: "a", username: "admin", role: "ADMIN", orgId: null, workspaces: [] } as unknown as Me;

// The fixture rule is DELIBERATELY fictional — "frobnicator" and its params exist nowhere in
// the FE source, so everything that renders below is proof of descriptor-driven-ness.
const FROBNICATOR = {
  key: "pointsman.guardrails.rules.frobnicator",
  value: {
    enabled: true, mode: "monitor", stage: "input", stages: ["input"], order: 300,
    "quux-level": 4,
    "legacy-knob": "opaque",   // stored but NOT declared → read-only chip, never a control
    param_descriptors: [
      { name: "quux-level", shape: "bounded_int", min: 1, max: 9, class: "live", clamp: "none", secret: false },
      { name: "grind-mode", shape: "enum", members: ["coarse", "fine"], class: "live", clamp: "none", secret: false },
      { name: "facets", shape: "string_set", members: ["EMAIL", "SSN", "CREDIT_CARD", "PHONE"],
        class: "live", clamp: "unruled", secret: false },
      { name: "seed-spec", shape: "string", class: "boot", clamp: "none", secret: false },
      { name: "api-key", shape: "string", class: "live", clamp: "none", secret: true, present: true },
      { name: "backup-key", shape: "string", class: "live", clamp: "none", secret: true, present: false },
    ],
  },
  source: "default", mutability: "live", description: "a wholly fictional check for the pins",
};

const EFFECTIVE = {
  routing: [], budgets: [], cache: [],
  guardrails: [
    { key: "pointsman.guardrails.enabled", value: true, source: "default", mutability: "boot", description: "d" },
    FROBNICATOR,
  ],
};

function health(): GuardrailHealthResponse {
  return {
    window_hours: 168, bucket_hours: 24,
    scopes: { counts: "cluster-wide", latency: "this-instance" },
    rules: [], latency: [],
    summary: { rules_enabled: 1, enforce: 0, monitor: 1, external_rules: 0, events_open: 0, events_closed: 0 },
    audit_sample_rate: 1.0, exact: true,
  };
}

async function openDetail() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false }, mutations: { retry: false } } });
  render(
    <QueryClientProvider client={qc}><MemoryRouter><ControlGuardrails /></MemoryRouter></QueryClientProvider>,
  );
  const user = userEvent.setup();
  await user.click(await screen.findByTestId("rule-row"));
  return { user, detail: await screen.findByTestId("rule-detail") };
}

beforeEach(() => {
  mockAuth.me = ADMIN;
  effectiveMock.mockResolvedValue(EFFECTIVE);
  healthMock.mockResolvedValue(health());
  updateMock.mockResolvedValue(undefined);
});
afterEach(() => { effectiveMock.mockReset(); healthMock.mockReset(); updateMock.mockReset(); });

describe("M-DESCRIPTOR-DRIVEN: a param no FE code mentions renders correctly", () => {
  it("quux-level (fictional) renders a live numeric input holding the served value", async () => {
    const { detail } = await openDetail();
    const input = within(detail).getByRole("textbox", { name: "quux-level" });
    expect(input).toHaveValue("4");
    expect(within(detail).getByText("1 to 9.")).toBeInTheDocument();
  });

  it("grind-mode (fictional) renders a segmented enum of exactly the declared members", async () => {
    const { detail } = await openDetail();
    const group = within(detail).getByRole("group", { name: "grind-mode" });
    expect(within(group).getAllByRole("button").map((b) => b.textContent)).toEqual(["coarse", "fine"]);
  });

  it("members come from the SERVER, server casing — the FE's frozen PII_TYPES copy is dead", async () => {
    const { detail } = await openDetail();
    const chips = within(detail).getByRole("group", { name: "facets" });
    expect(within(chips).getAllByRole("button").map((b) => b.textContent))
      .toEqual(["EMAIL", "SSN", "CREDIT_CARD", "PHONE"]);
  });
});

describe("M-BOOT-AFFORDANCE: boot params get zero affordance", () => {
  it("seed-spec renders read-only with the restart badge, no input, and the boot note", async () => {
    const { detail } = await openDetail();
    const row = within(detail).getByTestId("param-seed-spec");
    expect(within(row).getByTestId("boot-param")).toHaveTextContent("restart required");
    expect(within(row).queryByRole("textbox")).toBeNull();
    expect(within(row).queryByRole("switch")).toBeNull();
    expect(within(detail).getByTestId("boot-note"))
      .toHaveTextContent(/read when the gateway boots.*Set in gateway config and restart/);
  });
});

describe("M-SECRET-STATE: state-not-value, both states", () => {
  it("present:true renders 'set' with an EMPTY write-only replace field; present:false renders 'not set'", async () => {
    const { detail } = await openDetail();
    const set = within(detail).getByTestId("param-api-key");
    expect(within(set).getByText("set")).toBeInTheDocument();
    const replace = within(set).getByRole("textbox", { name: "api-key (write-only)" });
    expect(replace).toHaveValue("");
    expect(replace).toHaveAttribute("placeholder", "enter a new key to replace it");

    const unset = within(detail).getByTestId("param-backup-key");
    expect(within(unset).getByText("not set")).toBeInTheDocument();
  });

  it("Remove on a SET secret sends the explicit clear sentinel (null); an unset secret offers no Remove", async () => {
    const { user, detail } = await openDetail();
    const set = within(detail).getByTestId("param-api-key");
    await user.click(within(set).getByRole("button", { name: "remove api-key" }));
    expect(updateMock).toHaveBeenCalledWith("frobnicator",
      expect.objectContaining({ params: expect.objectContaining({ "api-key": null }) }));

    const unset = within(detail).getByTestId("param-backup-key");
    expect(within(unset).queryByRole("button", { name: /remove/ })).toBeNull();
  });

  it("typing a replacement sends it and the field clears — the value never persists in the DOM", async () => {
    const { user, detail } = await openDetail();
    const replace = within(detail).getByRole("textbox", { name: "api-key (write-only)" });
    await user.type(replace, "sk-new-credential-1");
    await user.tab();
    expect(updateMock).toHaveBeenCalledWith("frobnicator",
      expect.objectContaining({ params: expect.objectContaining({ "api-key": "sk-new-credential-1" }) }));
    expect(within(detail).getByRole("textbox", { name: "api-key (write-only)" })).toHaveValue("");
  });
});

describe("clamp + undeclared params", () => {
  it("unruled renders its disclosure line under the param", async () => {
    const { detail } = await openDetail();
    const row = within(detail).getByTestId("param-facets");
    expect(within(row).getByTestId("unruled-line"))
      .toHaveTextContent("Global only. How this behaves per tenant has not been decided yet.");
  });

  it("a stored param with NO descriptor renders read-only — never a guessed control", async () => {
    const { detail } = await openDetail();
    const chip = within(detail).getByTestId("unknown-param");
    expect(chip).toHaveTextContent("legacy-knob");
    expect(within(chip).queryByRole("textbox")).toBeNull();
  });
});

describe("M-REJECTION-VERBATIM: the server adjudicates, the editor relays", () => {
  it("an out-of-range value IS sent (exactly one PUT) and the rejection renders verbatim", async () => {
    updateMock.mockRejectedValue(new Error("'quux-level' must be between 1 and 9, got 40"));
    const { user, detail } = await openDetail();
    const input = within(detail).getByRole("textbox", { name: "quux-level" });
    await user.clear(input);
    await user.type(input, "40");
    await user.tab();

    // the call-count pin: the editor did NOT pre-adjudicate — the server got asked
    expect(updateMock).toHaveBeenCalledTimes(1);
    expect(updateMock).toHaveBeenCalledWith("frobnicator",
      expect.objectContaining({ params: expect.objectContaining({ "quux-level": 40 }) }));
    const box = await within(detail).findByTestId("param-rejection");
    expect(box).toHaveTextContent("Not saved.");
    expect(box).toHaveTextContent("'quux-level' must be between 1 and 9, got 40");
    expect(box).toHaveTextContent("The previous value is still in effect.");
  });
});
