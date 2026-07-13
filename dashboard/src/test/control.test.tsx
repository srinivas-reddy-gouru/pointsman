/**
 * P5a — Control: the honest read surface. The load-bearing pin is NO-LYING-CONTROLS:
 * boot/refreshable/live entries render as VALUES with badges and NO edit affordance
 * (M-LYING-TOGGLE: render a switch inside ConfigRow → red). Editing exists only where
 * the DB is truth — the org-limits five-field editor, pinned by round-trip here.
 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import ControlRouting from "@/pages/control/Routing";
import ControlGuardrails from "@/pages/control/Guardrails";
import ControlBudgets from "@/pages/control/Budgets";
import ControlCache from "@/pages/control/Cache";
import { visibleSections } from "@/shell/nav";
import type { Me } from "@/lib/api";

const entry = (key: string, value: unknown, mutability: string, source = "yaml",
               description = "a calm teaching line") => ({ key, value, source, mutability, description });

const EFFECTIVE = {
  routing: [
    entry("illg.routing.default-strategy", "weighted-random", "refreshable", "default"),
    entry("illg.routing.groups.chat-smart", {
      strategy: "weighted-random", downgrade_to: null, when: "#headers['X-Priority'] == 'high'",
      description: "Fast multi-provider chat", learned_weights: true,
      candidates: [{ provider: "openai", model: "gpt-4o-mini", weight: 7 },
                   { provider: "anthropic", model: "claude-haiku-4-5", weight: 3 }],
    }, "boot"),
    entry("illg.fallback.max-attempts", 3, "boot"),
    entry("illg.routing.rules", [], "boot", "yaml",
      "cold-boot seed patterns — not live routing (the registry routes)"),
  ],
  guardrails: [
    entry("illg.guardrails.enabled", true, "boot", "default"),
    entry("illg.guardrails.allow-request-override", false, "boot", "default"),
    entry("illg.guardrails.audit-sample-rate", 1.0, "boot", "default"),
    // DELIBERATELY SHUFFLED — the page must sort by (stage, order), the data, never the array.
    // P5b: rule entries are mutability "live"; cheap params (max/types) present; regex rules
    // carry a boot `patterns` facet.
    ...([
      ["secrets", "input", 300, true, "enforce", {}],
      ["response-pii", "output", 200, false, "monitor", { types: ["email", "ssn"] }],
      ["allowed-models", "input", 50, true, "enforce", { models: [] }],
      ["max-response-tokens", "output", 100, true, "enforce", { max: 32768 }],
      ["pii", "input", 250, false, "monitor", { action: "redact", types: ["email"] }],
      ["blocked-pattern", "input", 200, true, "enforce", { patterns: [], patterns_source: "gateway-config" }],
      ["max-messages", "input", 150, true, "enforce", { max: 200 }],
      ["response-blocked-pattern", "output", 150, true, "enforce", { patterns: [], patterns_source: "gateway-config" }],
      ["prompt-injection-heuristic", "input", 220, true, "monitor", {}],
    ] as [string, string, number, boolean, string, Record<string, unknown>][])
      .map(([r, stage, order, enabled, mode, params]) => entry(`illg.guardrails.rules.${r}`,
        { enabled, mode, stage, order, ...params }, "live", "default")),
  ],
  budgets: [
    entry("illg.ratelimit.strategy", "token-bucket", "refreshable", "default"),
    entry("illg.ratelimit.global-rpm", null, "refreshable", "default",
      "tenant-wide RPM ceiling — null means uncapped"),
  ],
  cache: [
    entry("illg.cache.enabled", true, "boot"),
    entry("illg.cache.l1.max-size", 10000, "boot", "default"),
    entry("illg.cache.modalities.text.threshold", 0.95, "live", "env-override",
      "L2 cosine match floor — tunable at runtime via the operator's actuator flow"),
    entry("illg.cache.l2.ttl-hours", 24, "boot"),
  ],
};

const ORGS = [
  { id: "o1", name: "Acme", max_budget: null, rpm_limit: null, tpm_limit: 9000,
    concurrency_limit: null, budget_window: "MONTHLY", status: "ACTIVE", created_at: "2026-07-01T00:00:00Z" },
];

const fetchMock = vi.fn();
function json(status: number, body: unknown) {
  return new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });
}

function stub() {
  fetchMock.mockImplementation((url: string) => {
    if (url.includes("/admin/control/guardrails/")) return Promise.resolve(new Response(null, { status: 204 }));
    if (url.includes("/admin/control/effective")) return Promise.resolve(json(200, EFFECTIVE));
    if (url.includes("/limits")) return Promise.resolve(json(200, { ...ORGS[0], rpm_limit: 42 }));
    if (url.includes("/admin/organizations")) return Promise.resolve(json(200, ORGS));
    return Promise.resolve(json(200, []));
  });
}

function renderPage(Page: React.ComponentType) {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}><MemoryRouter><Page /></MemoryRouter></QueryClientProvider>,
  );
}

beforeEach(() => {
  vi.stubGlobal("fetch", fetchMock);
  document.cookie = "XSRF-TOKEN=tok; path=/";
  stub();
});
afterEach(() => { fetchMock.mockReset(); vi.unstubAllGlobals(); });

describe("NO-LYING-CONTROLS (the phase's load-bearing pin)", () => {
  it("config rows render values with badges and ZERO edit affordances (M-LYING-TOGGLE's target)", async () => {
    renderPage(ControlCache);
    const rows = await screen.findAllByTestId("config-row");
    expect(rows.length).toBeGreaterThan(0);
    for (const row of rows) {
      expect(within(row).queryAllByRole("button")).toHaveLength(0);
      expect(within(row).queryAllByRole("checkbox")).toHaveLength(0);
      expect(within(row).queryAllByRole("switch")).toHaveLength(0);
      expect(within(row).queryAllByRole("textbox")).toHaveLength(0);
    }
  });

  it("the badge vocabulary renders: boot shows 'set in gateway config' with the mono key", async () => {
    renderPage(ControlCache);
    await screen.findAllByTestId("config-row");
    const badges = screen.getAllByTestId("mutability-badge");
    expect(badges.some((b) => b.textContent === "set in gateway config")).toBe(true);
    expect(badges.some((b) => b.textContent === "live")).toBe(true);
    expect(screen.getByText("illg.cache.l1.max-size")).toBeInTheDocument();   // the mono key
  });
});

describe("the four pages", () => {
  it("Routing: the groups table renders strategy, weighted candidates, and the when expression", async () => {
    renderPage(ControlRouting);
    expect(await screen.findByText("chat-smart")).toBeInTheDocument();
    expect(screen.getByText(/openai \/ gpt-4o-mini/)).toBeInTheDocument();
    expect(screen.getByText(/w7/)).toBeInTheDocument();
    expect(screen.getByText("#headers['X-Priority'] == 'high'")).toBeInTheDocument();
  });

  it("Routing: the legacy entries carry the cold-boot honesty description", async () => {
    renderPage(ControlRouting);
    await screen.findByText("chat-smart");
    expect(screen.getByText(/cold-boot seed patterns — not live routing/)).toBeInTheDocument();
  });

  it("Guardrails THE SEQUENCE PIN: cards render in the DATA's (stage, order) — the chain's real walk", async () => {
    renderPage(ControlGuardrails);
    const cards = await screen.findAllByTestId("gate-card");
    // the fixture array is shuffled; the true chain order must come out
    expect(cards.map((c) => c.dataset.rule)).toEqual([
      "allowed-models", "max-messages", "blocked-pattern", "prompt-injection-heuristic",
      "pii", "secrets",
      "max-response-tokens", "response-blocked-pattern", "response-pii",
    ]);
  });

  it("Guardrails the PHASE-SPLIT pin: request rules before the model marker, response after", async () => {
    renderPage(ControlGuardrails);
    await screen.findAllByTestId("gate-card");
    const all = Array.from(document.querySelectorAll(
      "[data-testid=gate-card], [data-testid=model-marker]"));
    const markerAt = all.findIndex((el) => el.getAttribute("data-testid") === "model-marker");
    const before = all.slice(0, markerAt).map((el) => el.getAttribute("data-rule"));
    const after = all.slice(markerAt + 1).map((el) => el.getAttribute("data-rule"));
    expect(before).toHaveLength(6);
    expect(after).toEqual(["max-response-tokens", "response-blocked-pattern", "response-pii"]);
  });

  it("Guardrails M-REGEX-BADGED: enabled/mode toggle on the regex rules, but patterns is read-only-badged", async () => {
    renderPage(ControlGuardrails);
    const cards = await screen.findAllByTestId("gate-card");
    const blocked = cards.find((c) => c.dataset.rule === "blocked-pattern")!;
    // enabled/mode ARE editable even on a regex rule
    expect(within(blocked).getByRole("switch", { name: /blocked-pattern enabled/i })).toBeInTheDocument();
    expect(within(blocked).getByRole("button", { name: "enforce" })).toBeInTheDocument();
    // but patterns render read-only-badged — no input/toggle for that facet
    const patterns = within(blocked).getByTestId("regex-readonly");
    expect(patterns).toHaveTextContent(/gateway config/i);
    expect(within(patterns).queryByRole("textbox")).toBeNull();
    expect(within(patterns).queryByRole("switch")).toBeNull();
    // a cheap rule exposes its cap as a real control
    const maxMsg = cards.find((c) => c.dataset.rule === "max-messages")!;
    expect(within(maxMsg).getByRole("textbox", { name: /max cap/i })).toBeInTheDocument();
  });

  it("Guardrails live-save: flipping a rule's mode PUTs the write to the settings endpoint", async () => {
    renderPage(ControlGuardrails);
    const cards = await screen.findAllByTestId("gate-card");
    const user = userEvent.setup();
    const secrets = cards.find((c) => c.dataset.rule === "secrets")!;   // enforce → click monitor
    await user.click(within(secrets).getByRole("button", { name: "monitor" }));
    const put = fetchMock.mock.calls.find(([u, init]) =>
      String(u).includes("/admin/control/guardrails/secrets") && (init as RequestInit)?.method === "PUT");
    expect(put).toBeDefined();
    const body = JSON.parse((put![1] as RequestInit).body as string);
    expect(body).toMatchObject({ enabled: true, mode: "monitor" });
  });

  it("Guardrails disabled-routing: a disabled rule is GHOSTED and the flow routes past on dashed threads", async () => {
    renderPage(ControlGuardrails);
    const cards = await screen.findAllByTestId("gate-card");
    const pii = cards.find((c) => c.dataset.rule === "pii")!;
    expect(pii.dataset.ghost).toBe("true");
    expect(within(pii).getByText("skipped")).toBeInTheDocument();
    expect(within(pii).getByText(/would guard against/i)).toBeInTheDocument();
    expect(screen.getAllByTestId("thread-dashed").length).toBeGreaterThanOrEqual(2);
    const chainbar = screen.getByTestId("chainbar");
    expect(chainbar).toHaveTextContent("set in gateway config");
  });

  it("Cache: the live threshold's copy names the actuator flow (reported, not proxied)", async () => {
    renderPage(ControlCache);
    const copy = await screen.findByTestId("threshold-actuator-copy");
    expect(copy).toHaveTextContent("/actuator/env");
    expect(copy).toHaveTextContent("/actuator/refresh");
  });

  it("Budgets: nulls render as uncapped, never as zero", async () => {
    renderPage(ControlBudgets);
    expect(await screen.findByText("Acme")).toBeInTheDocument();
    expect(screen.getAllByText("uncapped").length).toBeGreaterThanOrEqual(2);
    expect(screen.getByText("9000")).toBeInTheDocument();
  });

  it("Budgets: the org editor carries ALL FIVE fields and PUTs the full replace", async () => {
    renderPage(ControlBudgets);
    const user = userEvent.setup();
    await user.click(await screen.findByTestId("edit-limits-Acme"));

    for (const id of ["RPM limit", "TPM limit", "Budget (USD)", "Concurrency", "Budget window"]) {
      expect(screen.getByLabelText(id)).toBeInTheDocument();
    }
    await user.type(screen.getByLabelText("RPM limit"), "42");
    await user.click(screen.getByTestId("save-limits"));

    const put = fetchMock.mock.calls.find(([u, init]) =>
      String(u).includes("/limits") && (init as RequestInit)?.method === "PUT");
    expect(put).toBeDefined();
    const body = JSON.parse((put![1] as RequestInit).body as string);
    expect(body).toEqual({
      rpm_limit: 42, tpm_limit: 9000, max_budget: null,
      concurrency_limit: null, budget_window: "MONTHLY",
    });
  });
});

describe("the nav gate (the §5 ruling)", () => {
  const base = { accountId: "a", username: "u", workspaces: [] };
  it("ADMIN sees the four Control pages; TENANT_ADMIN loses the section ENTIRELY", () => {
    const admin = visibleSections({ ...base, role: "ADMIN", orgId: null } as unknown as Me);
    const controlSection = admin.find((s) => s.key === "control");
    expect(controlSection?.pages.map((p) => p.label)).toEqual(
      ["Routing", "Guardrails", "Budgets & limits", "Cache"]);

    const ta = visibleSections({ ...base, role: "TENANT_ADMIN", orgId: "o1" } as unknown as Me);
    expect(ta.find((s) => s.key === "control")).toBeUndefined();
  });
});
