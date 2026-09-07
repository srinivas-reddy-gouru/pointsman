/**
 * UX-2 — the calm Guardrails page (layout authority: guardrails-v3-calm.html). Pins:
 *  · M-ONE-SECTION: the lifecycle PARTITIONS the estate — every rule in exactly one of
 *    Enforcing / Monitoring / Off, from effective state.
 *  · M-STATE-AGE (ruling A, the slice's honesty mutation): NO state-age claim renders anywhere —
 *    the detail says "evidence since <date>" or "no flags yet in this window", and the whole
 *    rendered page never matches "for N days". Mutation: add "monitoring for N days" copy → red.
 *  · M-ATTRIBUTION (ruling B): the evidence box renders per-org counts from flag_attribution —
 *    and never a false-positive claim (judgment stays the operator's).
 *  · M-EXACT-FOOTER: the footer's "exact" wording renders ONLY when the wire says exact:true;
 *    a sampled rate renders the estimates wording.
 *  · M-SERVER-TEACH: teaching copy is the SERVER's description — the frozen GUARDS map is dead;
 *    a rule the map never knew teaches itself.
 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import type { Me } from "@/lib/api";
import type { GuardrailHealthResponse, GuardrailRuleHealth } from "@/lib/guardrailHealth";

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

const ruleEntry = (name: string, stage: string, order: number, enabled: boolean, mode: string,
                   params: Record<string, unknown> = {}, description = `server teaching for ${name}`) => ({
  key: `pointsman.guardrails.rules.${name}`,
  value: { enabled, mode, stage, stages: [stage], order, ...params },
  source: "default", mutability: "live", description,
});

function healthRule(over: Partial<GuardrailRuleHealth>): GuardrailRuleHealth {
  return {
    name: "x", stages: ["input"], order: 0, enabled: true, mode: "monitor", external: false,
    fail_open_on_error: false,
    degradations: { failed_open: 0, failed_closed: 0, open_via_monitor: 0, open_via_override: 0 },
    buckets: [], activity: {
      block: { input: 0, output: 0 }, flag: { input: 0, output: 0 }, redact: { input: 0, output: 0 },
    },
    flag_attribution: [], earliest_flag: null, ...over,
  };
}

function health(rules: GuardrailRuleHealth[], over: Partial<GuardrailHealthResponse> = {}): GuardrailHealthResponse {
  return {
    window_hours: 168, bucket_hours: 24,
    scopes: { counts: "cluster-wide", latency: "this-instance" },
    rules, latency: [],
    summary: { rules_enabled: 3, enforce: 1, monitor: 1, external_rules: 0, events_open: 0, events_closed: 0 },
    audit_sample_rate: 1.0, exact: true, ...over,
  };
}

const EFFECTIVE = {
  routing: [], budgets: [], cache: [],
  guardrails: [
    { key: "pointsman.guardrails.enabled", value: true, source: "default", mutability: "boot", description: "d" },
    ruleEntry("blocked-pattern", "input", 200, true, "enforce", { patterns: [] }),
    ruleEntry("prompt-injection-heuristic", "input", 220, true, "monitor"),
    // a rule the old frozen GUARDS map never knew — it must teach itself from the server
    ruleEntry("mistral-moderation", "input", 520, false, "monitor", {},
      "Mistral moderation verdicts (any-category-true; monitor-first)"),
  ],
};

const MONITOR_HEALTH = healthRule({
  name: "prompt-injection-heuristic", order: 220,
  activity: { block: { input: 0, output: 0 }, flag: { input: 31, output: 3 }, redact: { input: 0, output: 0 } },
  flag_attribution: [{ tenant_id: "org-9a11beef", count: 31 }, { tenant_id: "org-77", count: 3 }],
  earliest_flag: "2026-07-18T09:00:00Z",
});

function renderPage() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}><MemoryRouter><ControlGuardrails /></MemoryRouter></QueryClientProvider>,
  );
}

beforeEach(() => {
  mockAuth.me = ADMIN;
  effectiveMock.mockResolvedValue(EFFECTIVE);
  healthMock.mockResolvedValue(health([MONITOR_HEALTH]));
  updateMock.mockResolvedValue(undefined);
});
afterEach(() => { effectiveMock.mockReset(); healthMock.mockReset(); updateMock.mockReset(); });

describe("M-ONE-SECTION: the lifecycle partitions the estate", () => {
  it("every rule renders in exactly one section, from effective state", async () => {
    renderPage();
    const enf = await screen.findByTestId("section-enf");
    const mon = screen.getByTestId("section-mon");
    const off = screen.getByTestId("section-off");
    const names = (s: HTMLElement) => within(s).queryAllByTestId("rule-row").map((r) => r.dataset.rule);
    expect(names(enf)).toEqual(["blocked-pattern"]);
    expect(names(mon)).toEqual(["prompt-injection-heuristic"]);
    expect(names(off)).toEqual(["mistral-moderation"]);
    // the doctrine line — the story the old page never told
    expect(screen.getByTestId("doctrine")).toHaveTextContent(/ship off by design/i);
  });
});

describe("M-STATE-AGE (ruling A): no state-age claim, ever", () => {
  it("the detail says 'evidence since', and 'for N days' renders NOWHERE on the page", async () => {
    renderPage();
    const user = userEvent.setup();
    const mon = await screen.findByTestId("section-mon");
    await user.click(within(mon).getAllByTestId("rule-row")[0]);
    const meta = within(await screen.findByTestId("rule-detail")).getByTestId("detail-meta");
    expect(meta).toHaveTextContent(/evidence since/i);
    // the honesty sweep: with the detail OPEN and data present, no state-age phrasing exists
    expect(document.body.textContent).not.toMatch(/for \d+\s*(day|week|month)/i);
    expect(document.body.textContent).not.toMatch(/monitoring for/i);
  });

  it("zero flags in window -> 'no flags yet in this window', never a fabricated date", async () => {
    healthMock.mockResolvedValue(health([healthRule({ name: "prompt-injection-heuristic", order: 220 })]));
    renderPage();
    const user = userEvent.setup();
    const mon = await screen.findByTestId("section-mon");
    await user.click(within(mon).getAllByTestId("rule-row")[0]);
    expect(within(await screen.findByTestId("rule-detail")).getByTestId("detail-meta"))
        .toHaveTextContent(/no flags yet in this window/i);
  });
});

describe("M-ATTRIBUTION (ruling B): attribution as data, judgment stays the operator's", () => {
  it("the evidence box renders per-org counts and never a false-positive claim", async () => {
    renderPage();
    const user = userEvent.setup();
    const mon = await screen.findByTestId("section-mon");
    await user.click(within(mon).getAllByTestId("rule-row")[0]);
    const box = within(await screen.findByTestId("rule-detail")).getByTestId("evidence-box");
    expect(box).toHaveTextContent("34 flags in 7d");
    expect(box).toHaveTextContent(/31 of them from org/);
    expect(box).toHaveTextContent("org-9a11");
    expect(box.textContent).not.toMatch(/false.?positive/i);   // judgment never renders as data
  });
});

describe("M-EXACT-FOOTER: conditional exactness, keyed off the wire", () => {
  it("exact:true -> the exact wording", async () => {
    renderPage();
    const footer = await screen.findByTestId("exactness-footer");
    expect(footer).toHaveTextContent(/exact \(audit-backed\)/i);
  });

  it("exact:false -> estimates wording naming the rate; 'exact' absent", async () => {
    healthMock.mockResolvedValue(health([MONITOR_HEALTH], { audit_sample_rate: 0.25, exact: false }));
    renderPage();
    const footer = await screen.findByTestId("exactness-footer");
    expect(footer).toHaveTextContent(/estimates/i);
    expect(footer).toHaveTextContent("0.25");
    expect(footer.textContent).not.toMatch(/are exact/i);
  });
});

describe("M-SERVER-TEACH: the GUARDS map is dead", () => {
  it("a rule the frozen map never knew teaches itself from the server description", async () => {
    renderPage();
    const user = userEvent.setup();
    const off = await screen.findByTestId("section-off");
    await user.click(within(off).getAllByTestId("rule-row")[0]);
    expect(within(await screen.findByTestId("rule-detail")).getByTestId("detail-teach"))
        .toHaveTextContent("Mistral moderation verdicts");
    // and the old filler line is gone forever
    expect(document.body.textContent).not.toContain("a class of unwanted request");
  });
});

describe("M-CHAIN-OFF-LOUD: the master kill switch cannot be silent", () => {
  it("chain disabled -> the banner renders: nothing below is running", async () => {
    effectiveMock.mockResolvedValue({
      ...EFFECTIVE,
      guardrails: [
        { key: "pointsman.guardrails.enabled", value: false, source: "default", mutability: "boot", description: "d" },
        ...EFFECTIVE.guardrails.filter((e) => e.key !== "pointsman.guardrails.enabled"),
      ],
    });
    renderPage();
    const banner = await screen.findByTestId("chain-off-banner");
    expect(banner).toHaveTextContent(/chain is off/i);
    expect(banner).toHaveTextContent(/nothing below is running/i);
    expect(banner).toHaveTextContent(/set in gateway config/i);
  });

  it("chain enabled -> the banner's copy is absent everywhere (silence = normal, the N-2b rule)", async () => {
    renderPage();
    await screen.findByTestId("section-enf");
    expect(screen.queryByTestId("chain-off-banner")).toBeNull();
    expect(document.body.textContent).not.toMatch(/nothing below is running/i);
  });
});

describe("the monitoring row's figure", () => {
  it("monitoring rows show flags (input+output of ONE action; the split lives in the detail)", async () => {
    renderPage();
    const mon = await screen.findByTestId("section-mon");
    expect(within(mon).getAllByTestId("rule-row")[0]).toHaveTextContent("34 flags | 7d");
  });
});
