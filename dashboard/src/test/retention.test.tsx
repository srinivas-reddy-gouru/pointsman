/**
 * Retention-b2 — the tenant retention page. Pins:
 *  · M-EFFECTIVE-FROM-SERVER (the decisive fixture): the cap is 45, NOT 30 — any client-side
 *    Math.min(n, 30) renders 30 and reddens. The page renders exactly what the wire says.
 *  · M-CAP-ONLY-WHEN-BITES: three states from fixtures — bites (note renders, naming the cap),
 *    slack (no note), uncapped/cap_days null (no note). Mutation: render whenever a cap exists → red.
 *  · M-PER-KNOB-ROWS: flags 90 ≠ degraded 120 render as TWO rows with distinct values.
 *    Mutation: merge → red.
 *  · M-SERVER-OWNED-FLOOR: a below-floor save ISSUES the PUT and renders the SERVER's rejection
 *    with the prior value intact. Mutation: reject locally without calling → red (the mock's
 *    call count is the pin).
 *  · M-LYING-TOGGLE's target: the operator rows carry ZERO edit affordances.
 *  · defaulted-vs-set copy.
 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import type { Me } from "@/lib/api";
import { ApiError } from "@/lib/api";
import type { RetentionEffective } from "@/lib/orgs";

const { mockAuth, effectiveMock, putMock } = vi.hoisted(() => ({
  mockAuth: { me: null as Me | null },
  effectiveMock: vi.fn(),
  putMock: vi.fn(),
}));
vi.mock("@/auth/AuthContext", () => ({ useAuth: () => ({ status: "authenticated", me: mockAuth.me }) }));
vi.mock("@/lib/orgs", async (orig) => ({
  ...(await orig<typeof import("@/lib/orgs")>()),
  orgs: { retentionEffective: effectiveMock, updateRetention: putMock },
}));

import ControlRetention from "@/pages/control/Retention";

const TENANT: Me = { accountId: "t", username: "ta", role: "TENANT_ADMIN",
  orgId: "org-1", workspaces: [] } as unknown as Me;

function effective(over: Partial<RetentionEffective> = {}): RetentionEffective {
  return {
    configured: 400, defaulted: false, days: 400, floor: 30, max: 3650,
    spend_rollups_days: 400,
    // THE DECISIVE FIXTURE: the cap is 45 — a client-side min(n, 30) is provably wrong
    routing_decisions: { days: 45, capped: true, cap_days: 45 },
    operator: { usage_events_days: 730, guardrail_compliance_days: 365,
      guardrail_flag_days: 90, guardrail_degraded_days: 120 },
    ...over,
  };
}

function renderPage() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false }, mutations: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}><MemoryRouter><ControlRetention /></MemoryRouter></QueryClientProvider>,
  );
}

beforeEach(() => {
  mockAuth.me = TENANT;
  effectiveMock.mockResolvedValue(effective());
  putMock.mockResolvedValue({});
});
afterEach(() => { effectiveMock.mockReset(); putMock.mockReset(); });

describe("M-EFFECTIVE-FROM-SERVER", () => {
  it("renders the SERVER's effective - cap 45, not a client-side min(n, 30)", async () => {
    renderPage();
    const note = await screen.findByTestId("cap-note");
    expect(note).toHaveTextContent("45 days");         // the server's cap, verbatim
    expect(note).toHaveTextContent("stays at 45");     // the server's effective, verbatim
    expect(note.textContent).not.toMatch(/\b30\b/);    // min(n,30) has no fingerprint here
  });
});

describe("M-CAP-ONLY-WHEN-BITES: the three states", () => {
  it("slack: cap >= tenant value -> NO note", async () => {
    effectiveMock.mockResolvedValue(effective({
      routing_decisions: { days: 400, capped: false, cap_days: 900 } }));
    renderPage();
    await screen.findByTestId("retention-hint");
    expect(screen.queryByTestId("cap-note")).toBeNull();
  });

  it("uncapped: cap_days null -> NO note, the tenant value governs", async () => {
    effectiveMock.mockResolvedValue(effective({
      routing_decisions: { days: 400, capped: false, cap_days: null } }));
    renderPage();
    await screen.findByTestId("retention-hint");
    expect(screen.queryByTestId("cap-note")).toBeNull();
    expect(screen.getByText("Routing decisions").closest("div")!.parentElement!.parentElement!)
        .toHaveTextContent("400 days");
  });
});

describe("M-PER-KNOB-ROWS", () => {
  it("flags 90 and check failures 120 render as two rows with DISTINCT values", async () => {
    renderPage();
    await screen.findByTestId("operator-rows");
    const rows = screen.getByTestId("operator-rows");
    expect(within(rows).getByText("Guardrail monitor flags").closest("div")!.parentElement!.parentElement!)
        .toHaveTextContent("90 days");
    expect(within(rows).getByText("Guardrail check failures").closest("div")!.parentElement!.parentElement!)
        .toHaveTextContent("120 days");
  });
});

describe("M-SERVER-OWNED-FLOOR", () => {
  it("a below-floor save ISSUES the PUT and renders the server's own rejection, prior value intact", async () => {
    putMock.mockRejectedValue(new ApiError(400,
      "retention_days 14 is below the 30-day floor (the longest dashboard read window); omit or null for the gateway default",
      "invalid_request_error", null));
    renderPage();
    const user = userEvent.setup();
    const input = await screen.findByLabelText("Retention days");
    await user.clear(input);
    await user.type(input, "14");
    await user.click(screen.getByTestId("retention-save"));

    await waitFor(() => expect(putMock).toHaveBeenCalledWith("org-1", 14));   // the server adjudicates
    const err = await screen.findByTestId("retention-error");
    expect(err).toHaveTextContent("Not saved.");
    expect(err).toHaveTextContent("below the 30-day floor");     // the SERVER's message, verbatim
    expect(err).toHaveTextContent("still 400 days");             // prior value intact
    expect(screen.getByTestId("retention-hint")).toHaveTextContent("currently 400 days");
  });
});

describe("no lying controls + honest defaults", () => {
  it("the operator rows carry ZERO edit affordances", async () => {
    renderPage();
    const rows = await screen.findByTestId("operator-rows");
    expect(within(rows).queryAllByRole("textbox")).toHaveLength(0);
    expect(within(rows).queryAllByRole("switch")).toHaveLength(0);
    expect(within(rows).queryAllByRole("button")).toHaveLength(0);
    expect(within(rows).queryAllByRole("spinbutton")).toHaveLength(0);
  });

  it("defaulted-vs-set: the default is disclosed as a default, never a fabricated choice", async () => {
    effectiveMock.mockResolvedValue(effective({ configured: null, defaulted: true, days: 365 }));
    renderPage();
    expect(await screen.findByTestId("retention-hint"))
        .toHaveTextContent("365 days - the default; you haven't set one");
  });

  it("the range hint renders the server's floor and max - never literals", async () => {
    effectiveMock.mockResolvedValue(effective({ floor: 60, max: 1000 }));
    renderPage();
    await screen.findByTestId("retention-hint");
    expect(screen.getByText(/Between 60 and 1,000 days/)).toBeInTheDocument();
  });
});
