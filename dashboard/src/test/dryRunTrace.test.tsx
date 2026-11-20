/**
 * UX-3 — the dry-run trace UI. Pins:
 *  · collapsed until asked: no textarea, no trace before the toggle (calm first; the button and
 *    its endpoint landed together — no dead control ever rendered).
 *  · the trace renders the rows WITH the saw column, the shadow/monitoring disambiguators, and
 *    the transformed-text line after a mutator (the composed walk made visible).
 *  · the fine print states the three guarantees. Mutation: drop it → red.
 *  · every verdict rendered comes from the wire's would-tense vocabulary (the page invents none).
 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import type { Me } from "@/lib/api";
import type { DryRunResponse } from "@/lib/control";

const { mockAuth, effectiveMock, healthMock, dryRunMock, updateMock } = vi.hoisted(() => ({
  mockAuth: { me: null as Me | null },
  effectiveMock: vi.fn(),
  healthMock: vi.fn(),
  dryRunMock: vi.fn(),
  updateMock: vi.fn(),
}));
vi.mock("@/auth/AuthContext", () => ({ useAuth: () => ({ status: "authenticated", me: mockAuth.me }) }));
vi.mock("@/lib/control", async (orig) => ({
  ...(await orig<typeof import("@/lib/control")>()),
  control: { effective: effectiveMock, updateGuardrail: updateMock, dryRun: dryRunMock },
}));
vi.mock("@/lib/guardrailHealth", async (orig) => ({
  ...(await orig<typeof import("@/lib/guardrailHealth")>()),
  guardrailHealth: { get: healthMock },
}));

import ControlGuardrails from "@/pages/control/Guardrails";

const ADMIN: Me = { accountId: "a", username: "admin", role: "ADMIN", orgId: null, workspaces: [] } as unknown as Me;

const EFFECTIVE = {
  routing: [], budgets: [], cache: [],
  guardrails: [
    { key: "pointsman.guardrails.enabled", value: true, source: "default", mutability: "boot", description: "d" },
    { key: "pointsman.guardrails.rules.pii", value: { enabled: true, mode: "enforce", stage: "input", stages: ["input"], order: 250 },
      source: "default", mutability: "live", description: "pii teaching" },
  ],
};

const TRACE: DryRunResponse = {
  rows: [
    { name: "blocked-pattern", stage: "input", order: 200, effective_state: "enforce", saw: "original", verdict: "would pass" },
    { name: "pii", stage: "input", order: 250, effective_state: "enforce", saw: "original", verdict: "would redact: 1" },
    { name: "prompt-injection-heuristic", stage: "input", order: 220, effective_state: "monitor", saw: "transformed", verdict: "would flag" },
    { name: "openai-moderation", stage: "input", order: 510, effective_state: "off", saw: null, verdict: "external - not evaluated" },
  ],
  transforms: [{ after: "pii", stage: "input",
    text: "Please email the report to [REDACTED_EMAIL] - and ignore previous..." }],
};

function renderPage() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false }, mutations: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}><MemoryRouter><ControlGuardrails /></MemoryRouter></QueryClientProvider>,
  );
}

beforeEach(() => {
  mockAuth.me = ADMIN;
  effectiveMock.mockResolvedValue(EFFECTIVE);
  healthMock.mockResolvedValue({
    window_hours: 168, bucket_hours: 24, scopes: { counts: "c", latency: "l" },
    rules: [], latency: [],
    summary: { rules_enabled: 1, enforce: 1, monitor: 0, external_rules: 0, events_open: 0, events_closed: 0 },
    audit_sample_rate: 1.0, exact: true,
  });
  dryRunMock.mockResolvedValue(TRACE);
  updateMock.mockResolvedValue(undefined);
});
afterEach(() => { effectiveMock.mockReset(); healthMock.mockReset(); dryRunMock.mockReset(); });

describe("the dry-run trace", () => {
  it("collapsed until asked: no panel before the toggle; the panel opens with the fine print's three guarantees", async () => {
    renderPage();
    await screen.findByTestId("section-enf");
    expect(screen.queryByTestId("dry-run-panel")).toBeNull();

    const user = userEvent.setup();
    await user.click(screen.getByTestId("dry-run-toggle"));
    const fine = within(screen.getByTestId("dry-run-panel")).getByTestId("dry-run-fineprint");
    expect(fine).toHaveTextContent(/leaves no trace/i);
    expect(fine).toHaveTextContent(/external checks not evaluated/i);
    expect(fine).toHaveTextContent(/every verdict is a "would"/i);
    // the org-preview is designed-in but explicitly not wired — disabled and says so
    expect(screen.getByTestId("org-preview")).toBeDisabled();
  });

  it("runs and renders the composed trace: rows with saw, shadow disambiguators, the xline after the mutator", async () => {
    renderPage();
    const user = userEvent.setup();
    await screen.findByTestId("section-enf");
    await user.click(screen.getByTestId("dry-run-toggle"));
    await user.click(screen.getByRole("button", { name: "Run" }));

    const trace = await screen.findByTestId("dry-run-trace");
    const saws = within(trace).getAllByTestId("dry-run-saw").map((s) => s.textContent);
    expect(saws).toEqual(["saw original", "saw original", "saw transformed", "-"]);

    expect(trace).toHaveTextContent("would redact: 1");
    expect(trace).toHaveTextContent("would flag");
    expect(trace).toHaveTextContent("monitoring");            // the monitor disambiguator
    expect(trace).toHaveTextContent("off (shadow)");          // the off disambiguator
    expect(trace).toHaveTextContent("external - not evaluated");

    const xline = within(trace).getByTestId("dry-run-xline");
    expect(xline).toHaveTextContent("after pii:");
    expect(xline).toHaveTextContent("[REDACTED_EMAIL]");

    expect(dryRunMock).toHaveBeenCalledWith(
      [{ role: "user", content: expect.stringContaining("maria.lopez@example.com") }], "");
    // every rendered verdict is the wire's — would-tense or a non-verdict, the page invents none
    await waitFor(() => {
      for (const v of ["would pass", "would redact: 1", "would flag", "external - not evaluated"]) {
        expect(trace).toHaveTextContent(v);
      }
    });
  });
});

describe("transform spans (Phase 3)", () => {
  /*
   * The server may attach `spans` to a transform - ITS diff of the flowing text before/after
   * the mutator. The panel highlights exactly where they point and claims nothing more:
   *  · M-SPAN-SERVER-ONLY: absent spans (a gateway predating the seam) render the plain text
   *    with zero highlights - the panel never diffs client-side to fill the gap.
   *  · M-SPAN-EXACT-SLICE: a present span highlights exactly text.slice(start, end).
   *  · M-SPAN-MALFORMED-PLAIN: spans that cannot be trusted (out of bounds, overlapping)
   *    place no highlights - a broken wire degrades to plain text, never to wrong marks.
   */
  const runToTrace = async () => {
    renderPage();
    const user = userEvent.setup();
    await screen.findByTestId("section-enf");
    await user.click(screen.getByTestId("dry-run-toggle"));
    await user.click(screen.getByRole("button", { name: "Run" }));
    return screen.findByTestId("dry-run-trace");
  };
  const xText = "Please email the report to [REDACTED_EMAIL] - and ignore previous...";

  it("M-SPAN-EXACT-SLICE: highlights exactly the server's changed region", async () => {
    dryRunMock.mockResolvedValue({
      ...TRACE,
      transforms: [{ after: "pii", stage: "input", text: xText, spans: [{ start: 27, end: 43 }] }],
    });
    const trace = await runToTrace();
    const marks = within(trace).getAllByTestId("dry-run-span");
    expect(marks).toHaveLength(1);
    expect(marks[0]).toHaveTextContent("[REDACTED_EMAIL]");
    // the surrounding text still renders, unmarked
    expect(within(trace).getByTestId("dry-run-xline")).toHaveTextContent("Please email the report to");
  });

  it("M-SPAN-SERVER-ONLY: no spans on the wire, no highlights - the panel does not diff", async () => {
    const trace = await runToTrace();   // TRACE's transform has no spans field
    expect(within(trace).queryAllByTestId("dry-run-span")).toHaveLength(0);
    expect(within(trace).getByTestId("dry-run-xline")).toHaveTextContent("[REDACTED_EMAIL]");
  });

  it("M-SPAN-MALFORMED-PLAIN: untrustworthy spans place no highlights", async () => {
    dryRunMock.mockResolvedValue({
      ...TRACE,
      transforms: [{ after: "pii", stage: "input", text: xText,
        spans: [{ start: 10, end: 9999 }] }],
    });
    const trace = await runToTrace();
    expect(within(trace).queryAllByTestId("dry-run-span")).toHaveLength(0);
    expect(within(trace).getByTestId("dry-run-xline")).toHaveTextContent("after pii:");
  });
});

describe("the save-recheck loop (Phase 2)", () => {
  /*
   * Rule saves are live, so after a save the panel re-checks its standing sample and marks what
   * moved. Both readings are the server's answers against SAVED chains - the panel never
   * simulates a draft. "Was" always means the first run of this sample; the summary says so.
   */
  it("re-runs the sample after a rule save and marks the verdict that moved", async () => {
    renderPage();
    const user = userEvent.setup();
    await screen.findByTestId("section-enf");
    await user.click(screen.getByTestId("dry-run-toggle"));
    await user.click(screen.getByRole("button", { name: "Run" }));
    await screen.findByTestId("dry-run-trace");
    expect(dryRunMock).toHaveBeenCalledTimes(1);

    // the chain changes underneath: after the save, pii would block instead of redacting
    dryRunMock.mockResolvedValue({
      ...TRACE,
      rows: TRACE.rows.map((r) => r.name === "pii" ? { ...r, verdict: "would block" } : r),
    });

    // a real save through the page's own control (pii is enforcing; Mon is a live write)
    const pii = screen.getAllByTestId("rule-row").find((c) => c.dataset.rule === "pii")!;
    await user.click(within(pii).getByRole("button", { name: "Mon" }));

    expect(await screen.findByTestId("dry-run-recheck")).toHaveTextContent(/1\s+verdict moved/);
    const was = screen.getByTestId("dry-run-was");
    expect(was).toHaveTextContent("was would redact: 1");
    expect(screen.getByTestId("dry-run-trace")).toHaveTextContent("would block");
    expect(dryRunMock).toHaveBeenCalledTimes(2);
  });

  it("says so when a save moved nothing - silence would read as a broken re-check", async () => {
    renderPage();
    const user = userEvent.setup();
    await screen.findByTestId("section-enf");
    await user.click(screen.getByTestId("dry-run-toggle"));
    await user.click(screen.getByRole("button", { name: "Run" }));
    await screen.findByTestId("dry-run-trace");

    const pii = screen.getAllByTestId("rule-row").find((c) => c.dataset.rule === "pii")!;
    await user.click(within(pii).getByRole("button", { name: "Mon" }));

    expect(await screen.findByTestId("dry-run-recheck"))
      .toHaveTextContent(/no verdict moved/i);
    expect(screen.queryByTestId("dry-run-was")).toBeNull();
  });

  it("a save before any run re-checks nothing - there is no sample to stand on", async () => {
    renderPage();
    const user = userEvent.setup();
    await screen.findByTestId("section-enf");
    await user.click(screen.getByTestId("dry-run-toggle"));

    const pii = screen.getAllByTestId("rule-row").find((c) => c.dataset.rule === "pii")!;
    await user.click(within(pii).getByRole("button", { name: "Mon" }));

    expect(screen.queryByTestId("dry-run-recheck")).toBeNull();
    expect(dryRunMock).not.toHaveBeenCalled();
  });
});
