/**
 * P5a — Control: the honest read surface. The load-bearing pin is NO-LYING-CONTROLS:
 * boot/refreshable/live entries render as VALUES with badges and NO edit affordance
 * (M-LYING-TOGGLE: render a switch inside ConfigRow → red). Editing exists only where
 * the DB is truth — the org-limits five-field editor, pinned by round-trip here.
 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { act, render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import ControlRouting from "@/pages/control/Routing";
import { STRATEGY_CATALOG } from "@/pages/control/strategyCatalog";
import ControlGuardrails from "@/pages/control/Guardrails";
import ControlBudgets from "@/pages/control/Budgets";
import ControlCache from "@/pages/control/Cache";
import { visibleSections } from "@/shell/nav";
import type { Me } from "@/lib/api";

// The Guardrails page branches on role (P5c): ADMIN → global editor, TENANT_ADMIN → tenant panel.
// Mock the auth store so a test can pick the role; default ADMIN keeps the global-page tests intact.
const mockAuth: { me: Me | null } = { me: null };
vi.mock("@/auth/AuthContext", () => ({
  useAuth: () => ({ status: "authenticated", me: mockAuth.me, login: vi.fn(), logout: vi.fn() }),
}));
const ADMIN_ME = { accountId: "a", username: "admin", workspaces: [], role: "ADMIN", orgId: null } as unknown as Me;
const TENANT_ME = { accountId: "t", username: "ta", workspaces: [], role: "TENANT_ADMIN", orgId: "o1" } as unknown as Me;

const entry = (key: string, value: unknown, mutability: string, source = "yaml",
               description = "a calm teaching line") => ({ key, value, source, mutability, description });

const EFFECTIVE = {
  routing: [
    entry("pointsman.routing.default-strategy", "weighted-random", "refreshable", "default"),
    entry("pointsman.routing.groups.chat-smart", {
      strategy: "weighted-random", downgrade_to: null, when: "#headers['X-Priority'] == 'high'",
      description: "Fast multi-provider chat", learned_weights: true,
      candidates: [{ provider: "openai", model: "gpt-4o-mini", weight: 7 },
                   { provider: "anthropic", model: "claude-haiku-4-5", weight: 3 }],
    }, "boot"),
    entry("pointsman.fallback.max-attempts", 3, "boot"),
    entry("pointsman.routing.rules", [], "boot", "yaml",
      "cold-boot seed patterns - not live routing (the registry routes)"),
  ],
  guardrails: [
    entry("pointsman.guardrails.enabled", true, "boot", "default"),
    entry("pointsman.guardrails.allow-request-override", false, "boot", "default"),
    entry("pointsman.guardrails.audit-sample-rate", 1.0, "boot", "default"),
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
      // UX-4b: the real wire serves param_descriptors — this entry carries max's declaration
      // so the ported pin exercises the descriptor-driven control (the old hand-coded CapInput
      // died with editableParamKeys)
      ["max-messages", "input", 150, true, "enforce", { max: 200, param_descriptors: [
        { name: "max", shape: "bounded_int", min: 0, max: 1_000_000, class: "live", clamp: "min", secret: false },
      ] }],
      ["response-blocked-pattern", "output", 150, true, "enforce", { patterns: [], patterns_source: "gateway-config" }],
      ["prompt-injection-heuristic", "input", 220, true, "monitor", {}],
    ] as [string, string, number, boolean, string, Record<string, unknown>][])
      .map(([r, stage, order, enabled, mode, params]) => entry(`pointsman.guardrails.rules.${r}`,
        { enabled, mode, stage, stages: [stage], order, ...params }, "live", "default")),
  ],
  budgets: [
    entry("pointsman.ratelimit.strategy", "token-bucket", "refreshable", "default"),
    entry("pointsman.ratelimit.global-rpm", null, "refreshable", "default",
      "Gateway-wide RPM ceiling shared across organizations - null means uncapped"),
  ],
  cache: [
    entry("pointsman.cache.enabled", true, "boot"),
    entry("pointsman.cache.l1.max-size", 10000, "boot", "default"),
    entry("pointsman.cache.modalities.text.threshold", 0.95, "live", "env-override",
      "L2 cosine match floor - tunable at runtime via the operator's actuator flow"),
    entry("pointsman.cache.l2.ttl-hours", 24, "boot"),
  ],
};

const ORGS = [
  { id: "o1", name: "Acme", max_budget: null, rpm_limit: null, tpm_limit: 9000,
    concurrency_limit: null, budget_window: "MONTHLY", status: "ACTIVE", created_at: "2026-07-01T00:00:00Z" },
];

// Slice 2b — the org's effective-read (the editor prefills + caps from THIS; no global caps → no ceilings).
const mv = (set: number | null) => ({ set, effective: set, ceiling: null, ceiling_source: null });
const EFFECTIVE_LIMITS = { rpm: mv(null), tpm: mv(9000), budget_usd: mv(null), concurrency: mv(null) };

// P5c — the tenant view (TenantRuleView[]): each rule's operator floor (global), the org's raw
// override (tenant), and the CLAMPED effective. Chosen to exercise every clamp shape.
const facet = (enabled: boolean, mode: string, params: Record<string, unknown> = {}) =>
  ({ enabled, mode, params });
const TENANT_VIEW = [
  // enforce floor, no override → effective enforce; the UI must forbid disable + downgrade
  { rule: "allowed-models", stage: "input", order: 50, tenant_policy: "tenant_may_relax",
    global: facet(true, "enforce", { models: ["gpt-4o"] }), tenant: null,
    effective: facet(true, "enforce", { models: ["gpt-4o"] }), patterns_source: null },
  { rule: "max-messages", stage: "input", order: 150, tenant_policy: "tighten_only",
    global: facet(true, "enforce", { max: 200 }), tenant: facet(true, "enforce", { max: 50 }),
    effective: facet(true, "enforce", { max: 50 }), patterns_source: null },
  { rule: "prompt-injection-heuristic", stage: "input", order: 220, tenant_policy: "tighten_only",
    global: facet(false, "monitor"), tenant: null, effective: facet(false, "monitor"), patterns_source: null },
  { rule: "pii", stage: "input", order: 250, tenant_policy: "tighten_only",
    global: facet(true, "enforce", { action: "redact", types: ["email"] }), tenant: null,
    effective: facet(true, "enforce", { action: "redact", types: ["email"] }), patterns_source: null },
  { rule: "secrets", stage: "input", order: 300, tenant_policy: "locked",
    global: facet(true, "enforce"), tenant: null, effective: facet(true, "enforce"), patterns_source: null },
  { rule: "response-pii", stage: "output", order: 200, tenant_policy: "tighten_only",
    global: facet(true, "monitor", { types: ["email"] }), tenant: null,
    effective: facet(true, "monitor", { types: ["email"] }), patterns_source: null },
];

const fetchMock = vi.fn();
function json(status: number, body: unknown) {
  return new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });
}

// UX-2: the calm page reads the health endpoint for activity figures — a minimal valid body
// (rules the page merges by name tolerate absence via optional access).
const HEALTH = {
  window_hours: 168, bucket_hours: 24,
  scopes: { counts: "cluster-wide", latency: "this-instance" },
  rules: [], latency: [],
  summary: { rules_enabled: 7, enforce: 6, monitor: 1, external_rules: 0, events_open: 0, events_closed: 0 },
  audit_sample_rate: 1.0, exact: true,
};

function stub() {
  fetchMock.mockImplementation((url: string) => {
    if (url.includes("/admin/ops/guardrails/health")) return Promise.resolve(json(200, HEALTH));
    // the tenant GET (P5c) — matched before the generic guardrails 204; the tenant PUT is
    // .../guardrails/{rule}/tenant which does NOT contain "/guardrails/tenant" and falls through.
    if (url.includes("/admin/control/guardrails/tenant")) return Promise.resolve(json(200, TENANT_VIEW));
    if (url.includes("/admin/control/guardrails/")) return Promise.resolve(new Response(null, { status: 204 }));
    if (url.includes("/admin/control/effective")) return Promise.resolve(json(200, EFFECTIVE));
    if (url.includes("/effective-limits")) return Promise.resolve(json(200, EFFECTIVE_LIMITS));
    if (url.includes("/limits")) return Promise.resolve(json(200, { ...ORGS[0], rpm_limit: 42 }));
    if (url.includes("/rules/page")) return Promise.resolve(json(200,{items:[],total:0,references:[]}));
    // Slice 1a: GET /admin/organizations is the paginated envelope; orgs.list unwraps .items
    if (url.includes("/admin/organizations")) return Promise.resolve(json(200, { items: ORGS, total_items: ORGS.length }));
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
  mockAuth.me = ADMIN_ME;   // default: the global editor (P5c tenant tests override this)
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

  it("the badge vocabulary renders: boot explains the required restart and preserves the technical key", async () => {
    renderPage(ControlCache);
    await screen.findAllByTestId("config-row");
    const badges = screen.getAllByTestId("mutability-badge");
    expect(badges.some((b) => b.textContent === "Restart required")).toBe(true);
    expect(badges.some((b) => b.textContent === "Runtime setting")).toBe(true);
    expect(screen.getByText("pointsman.cache.l1.max-size")).toBeInTheDocument();   // the mono key
  });
});

describe("the four pages", () => {
  /**
   * The page is two tabs after review: "How it works" (the flow, learned once) and "Current
   * settings" (the values, checked often). Mixing them was the reported problem - a newcomer was
   * handed config they could not read, an operator was handed a lesson they did not need.
   */
  const flow = () => renderPage(ControlRouting);
  const config = async () => {
    renderPage(ControlRouting);
    await userEvent.click(await screen.findByRole("tab", { name: /current settings/i }));
  };

  it("Routing: opens on the flow, and says what routing IS before any jargon", async () => {
    flow();
    // The first question a newcomer has is not "what is this set to" but "what is this".
    expect(await screen.findByTestId("routing-primer")).toHaveTextContent(/pointsman is the railway worker/i);
    expect(screen.getByText(/decides which AI model actually answers/i)).toBeInTheDocument();
  });

  it("Routing: the four stages are named as things that HAPPEN, in order", async () => {
    flow();
    await screen.findByTestId("routing-primer");
    for (const [n, title] of [[1, "Work out which model was asked for"],
                              [2, "Gather the models that could answer it"],
                              [3, "Pick one of them"],
                              [4, "Try someone else if that fails"]] as const) {
      expect(within(screen.getByTestId(`routing-stage-${n}`)).getByText(title)).toBeInTheDocument();
    }
  });

  it("Routing: the walkthrough traces a request, and says it sends nothing", async () => {
    // The reported fix: reading is a poor way to learn a decision procedure, so the flow is
    // drivable. The honesty label is not decoration - a walkthrough that reads like a live trace
    // is a lie a newcomer has no way to catch.
    flow();
    const sim = await screen.findByTestId("routing-walkthrough");
    expect(sim).toHaveTextContent(/Nothing is sent/i);
    expect(within(sim).getByTestId("sim-steps")).toHaveTextContent(/Step 1/);
  });

  it("Routing: the walkthrough re-runs when the request changes, and says why the group applied", async () => {
    // The picker opens on the group, because that is the branch with a choice in it.
    flow();
    await screen.findByTestId("routing-walkthrough");
    const steps = () => screen.getByTestId("sim-steps").textContent ?? "";

    // chat-smart is conditional, so with no header it does not apply and falls back.
    expect(steps()).toMatch(/carries no X-Priority header/i);
    expect(steps()).toMatch(/falls back to the plain routing rules/i);

    await userEvent.click(screen.getByTestId("sim-header-X-Priority"));
    expect(steps()).toMatch(/the request carries X-Priority: high/i);
    expect(steps()).toMatch(/shortlist is 2 models/i);
  });

  it("Routing: asking for a plain model does NOT let a group intercept it", async () => {
    // The reported confusion, and a real defect: the page told a reader who asked for
    // claude-haiku-4-5 that a group would take it and might serve gpt-4o-mini. CandidateResolver
    // resolves a group BY THE NAME ASKED FOR, so a plain model consults no group at all.
    flow();
    await screen.findByTestId("routing-walkthrough");
    await userEvent.selectOptions(screen.getByTestId("sim-model"), "gpt-4o-mini");

    const steps = screen.getByTestId("sim-steps").textContent ?? "";
    expect(steps).toMatch(/Just the one: "gpt-4o-mini" itself/);
    expect(steps).toMatch(/Groups are not consulted here/i);
    expect(steps).toMatch(/Nothing can quietly substitute a different model/i);
  });

  it("Routing: the picker separates groups from models, because asking for each is a different act", async () => {
    flow();
    await screen.findByTestId("routing-walkthrough");
    const select = screen.getByTestId("sim-model");
    const labels = [...select.querySelectorAll("optgroup")].map((g) => g.getAttribute("label"));
    expect(labels).toContain("Groups - a shortlist you named");
    expect(labels).toContain("Individual models");
  });

  it("Routing: animated signals follow only the simulated path and can be paused", async () => {
    flow();
    const graph = await screen.findByTestId("route-flow");
    expect(graph).toHaveTextContent("highlighted path is simulated");
    expect(graph.querySelectorAll('[data-on="false"] .route-signal')).toHaveLength(0);
    expect(graph.querySelectorAll('[data-on="true"] .route-signal').length).toBeGreaterThan(0);
    await userEvent.click(screen.getByRole("button", { name: "Pause signal animation" }));
    expect(graph).toHaveAttribute("data-motion", "false");
    await userEvent.click(screen.getByRole("button", { name: "Play signal animation" }));
    expect(graph).toHaveAttribute("data-motion", "true");
    await userEvent.selectOptions(screen.getByTestId("sim-model"), "a-model-nobody-registered");
    expect(graph.querySelector('[data-cable="ask>answer"]')).not.toBeInTheDocument();
    expect(graph.querySelectorAll('[data-on="false"] .route-signal')).toHaveLength(0);
  });

  it("Routing: the flow is a diagram, and hovering a step explains that step", async () => {
    // The diagram IS the trace, not a picture beside it - so hovering step 2 must describe what
    // happened to THIS request at step 2, not a generic caption.
    flow();
    await screen.findByTestId("route-flow");

    // The group in this fixture is conditional, so with no header it does not apply.
    await userEvent.hover(screen.getByTestId("flow-node-cond"));
    expect(screen.getByTestId("flow-detail")).toHaveTextContent(/falls back to the plain routing rules/i);
    await userEvent.hover(screen.getByTestId("flow-node-pick"));
    expect(screen.getByTestId("flow-detail")).toHaveTextContent(/Nothing to pick/i);

    // Switch the header on and the SAME two nodes describe a different journey.
    await userEvent.click(screen.getByTestId("sim-header-X-Priority"));
    await userEvent.hover(screen.getByTestId("flow-node-shortlist"));
    expect(screen.getByTestId("flow-detail")).toHaveTextContent(/shortlist is 2 models/i);
    await userEvent.hover(screen.getByTestId("flow-node-pick"));
    expect(screen.getByTestId("flow-detail")).toHaveTextContent(/weights decide how often/i);
  });

  it("Routing: a stage the request never reached says so, rather than just looking pale", async () => {
    // An uncoloured box reads as "nothing to report". "We never got this far" is a different fact
    // and the one that explains the rest of the diagram.
    flow();
    await screen.findByTestId("route-flow");
    await userEvent.selectOptions(screen.getByTestId("sim-model"), "a-model-nobody-registered");

    expect(screen.getByTestId("flow-node-isGroup")).toHaveAttribute("data-status", "stop");
    // Every node past the first fork is off the path and says so.
    for (const id of ["cond", "shortlist", "pick", "single", "fallback"]) {
      expect(screen.getByTestId(`flow-node-${id}`)).toHaveAttribute("data-on", "false");
    }
    await userEvent.hover(screen.getByTestId("flow-node-pick"));
    expect(screen.getByTestId("flow-detail-unreached"))
      .toHaveTextContent(/turned away before it got here/i);
  });

  it("Routing: the chart draws the plain-model path AROUND the group branch entirely", async () => {
    // The regression, drawn rather than written: asking for a model must not light the condition
    // check or the shortlist. If those ever light up for a plain model, the diagram is asserting
    // that a group can intercept a named model - which CandidateResolver never does.
    flow();
    await screen.findByTestId("route-flow");
    await userEvent.selectOptions(screen.getByTestId("sim-model"), "gpt-4o-mini");

    expect(screen.getByTestId("flow-node-single")).toHaveAttribute("data-on", "true");
    for (const id of ["cond", "shortlist", "pick"]) {
      expect(screen.getByTestId(`flow-node-${id}`), id).toHaveAttribute("data-on", "false");
    }

    // And asking for the group by name lights the other side.
    await userEvent.selectOptions(screen.getByTestId("sim-model"), "chat-smart");
    await userEvent.click(screen.getByTestId("sim-header-X-Priority"));
    expect(screen.getByTestId("flow-node-shortlist")).toHaveAttribute("data-on", "true");
    expect(screen.getByTestId("flow-node-single")).toHaveAttribute("data-on", "false");
  });

  it("Routing: every diagram node is a real button, so the flow is keyboard-reachable", async () => {
    flow();
    await screen.findByTestId("route-flow");
    for (const id of ["isGroup", "cond", "shortlist", "pick", "single", "fallback"]) {
      const node = screen.getByTestId(`flow-node-${id}`);
      // SVG groups, so role+tabindex rather than <button> - the obligation is the same.
      expect(node, id).toHaveAttribute("role", "button");
      expect(node, id).toHaveAttribute("tabindex", "0");
      expect(node, id).toHaveAttribute("aria-controls", "route-flow-detail");
      expect(node.getAttribute("aria-label"), id).toMatch(/^Step \d: /);
    }
    // Focus alone must drive the panel - hover-only would strand a keyboard user.
    await act(async () => { (screen.getByTestId("flow-node-fallback") as unknown as HTMLElement).focus(); });
    expect(screen.getByTestId("flow-detail")).toHaveTextContent(/Step 4/);
  });

  it("Routing: an unknown model name stops the walkthrough, and names the rule that stopped it", async () => {
    flow();
    await screen.findByTestId("routing-walkthrough");
    await userEvent.selectOptions(screen.getByTestId("sim-model"), "a-model-nobody-registered");
    const steps = screen.getByTestId("sim-steps");
    expect(steps).toHaveTextContent(/is not a name Pointsman knows/i);
    expect(steps).toHaveTextContent(/unknown-model setting, which is "reject"/i);
  });

  it("Routing: the flow explains the choosing rule in use, without the algorithm's name doing the work", async () => {
    flow();
    await screen.findByTestId("routing-primer");
    expect(screen.getByText(/wins about seven times as often/i)).toBeInTheDocument();
    // the count is DERIVED from the catalog - eleven today, and the button says whatever it is
    await userEvent.click(screen.getByRole("button", { name: new RegExp(`see all ${STRATEGY_CATALOG.length} rules`, "i") }));
    expect(screen.getByText(/Learns which model gives better answers/i)).toBeInTheDocument();
    expect(screen.getByText(/outside classifier that names the kind of work/i)).toBeInTheDocument();
  });

  it("Routing: a default rule the catalog knows (jev) is described - never called 'not a rule Pointsman has'", async () => {
    fetchMock.mockImplementation((url: string) => url.includes("/admin/control/effective")
      ? Promise.resolve(json(200, { ...EFFECTIVE, routing: [
          entry("pointsman.routing.default-strategy", "jev", "refreshable", "yaml"),
          entry("pointsman.routing.strategy-availability", { jev: "registered", priority: "registered" }, "boot"),
          ...EFFECTIVE.routing.slice(1)] }))
      : Promise.resolve(json(200, [])));
    flow();
    await screen.findByTestId("routing-primer");
    expect(screen.queryByTestId("routing-unknown-strategy")).toBeNull();
    expect(screen.getByText(/Sends the conversation to an outside classifier/i)).toBeInTheDocument();
  });

  it("Routing: the tenant opt-in control appears only for an external-classifier group and settles the hint preview (review F4)", async () => {
    fetchMock.mockImplementation((url: string) => url.includes("/admin/control/effective")
      ? Promise.resolve(json(200, { ...EFFECTIVE, routing: [
          ...EFFECTIVE.routing,
          entry("pointsman.routing.strategy-availability", { jev: "registered", priority: "registered" }, "boot"),
          entry("pointsman.jev.task-models", { code: ["claude-haiku-4-5", "gpt-4o-mini"] }, "boot"),
          entry("pointsman.routing.groups.jev-chat", {
            strategy: "jev", downgrade_to: null, when: null, description: null, learned_weights: false,
            candidates: [{ provider: "openai", model: "gpt-4o-mini", weight: 1 },
                         { provider: "anthropic", model: "claude-haiku-4-5", weight: 1 }],
          }, "boot")] }))
      : Promise.resolve(json(200, [])));
    flow();
    await screen.findByTestId("routing-primer");
    await userEvent.selectOptions(screen.getByTestId("sim-model"), "jev-chat");
    // no `when:` mentions X-Task-Type, so the hint comes from the external group's own control (S5)
    await userEvent.selectOptions(screen.getByTestId("sim-task-hint"), "code");
    // unknown by default: a conditional sentence, no winner
    expect(screen.getByText(/If this tenant has opted in to Jev/i)).toBeInTheDocument();
    await userEvent.selectOptions(screen.getByTestId("sim-tenant-eligibility"), "allowed");
    expect(screen.getByText(/applies your ranking: anthropic \/ claude-haiku-4-5/i)).toBeInTheDocument();
    await userEvent.selectOptions(screen.getByTestId("sim-tenant-eligibility"), "denied");
    expect(screen.getByText(/has not opted in to Jev, so the hint is not applied/i)).toBeInTheDocument();
    const urls = fetchMock.mock.calls.map((c) => String(c[0]));
    expect(urls.every((u) => u.includes("/admin/control/effective"))).toBe(true);
  });

  it("Routing (16 Oct 2026): a bandit group's card says what it optimises; other strategies say nothing", async () => {
    fetchMock.mockImplementation((url: string) => url.includes("/admin/control/effective")
      ? Promise.resolve(json(200, { ...EFFECTIVE, routing: [
          ...EFFECTIVE.routing,
          entry("pointsman.routing.groups.cheap-chat", {
            strategy: "bandit", objective: "cost", downgrade_to: null, when: null, description: null, learned_weights: false,
            candidates: [{ provider: "openai", model: "gpt-4o-mini", weight: 1 }],
          }, "boot"),
          entry("pointsman.routing.groups.best-chat", {
            strategy: "bandit", objective: "balanced", downgrade_to: null, when: null, description: null, learned_weights: false,
            candidates: [{ provider: "openai", model: "gpt-4o-mini", weight: 1 }],
          }, "boot")] }))
      : Promise.resolve(json(200, [])));
    flow();
    await screen.findByTestId("routing-primer");
    await userEvent.click(screen.getByRole("tab", { name: "Current settings" }));
    expect(await screen.findByTestId("routing-objective-cheap-chat")).toHaveTextContent("optimises: lowest observed cost");
    expect(screen.getByTestId("routing-objective-best-chat")).toHaveTextContent("optimises: balanced reward");
    expect(screen.getByTestId("routing-group-cheap-chat")).toHaveTextContent("no decision id");
    expect(screen.queryByTestId("routing-objective-chat-smart")).toBeNull();
  });

  it("Routing: the tenant opt-in control is absent when no group asks an outside classifier", async () => {
    flow();
    await screen.findByTestId("routing-primer");
    expect(screen.queryByTestId("sim-tenant-eligibility")).toBeNull();
    expect(screen.queryByTestId("sim-task-hint")).toBeNull();
  });

  it("Routing: inspecting a jev group reads the configuration and nothing else - no classifier is called", async () => {
    fetchMock.mockImplementation((url: string) => url.includes("/admin/control/effective")
      ? Promise.resolve(json(200, { ...EFFECTIVE, routing: [
          ...EFFECTIVE.routing,
          entry("pointsman.routing.groups.jev-chat", {
            strategy: "jev", downgrade_to: null, when: null, description: null, learned_weights: false,
            candidates: [{ provider: "openai", model: "gpt-4o-mini", weight: 1 },
                         { provider: "anthropic", model: "claude-haiku-4-5", weight: 1 }],
          }, "boot")] }))
      : Promise.resolve(json(200, [])));
    flow();
    await screen.findByTestId("routing-primer");
    await userEvent.click(await screen.findByRole("tab", { name: /try a change/i }));
    await userEvent.selectOptions(screen.getByTestId("rehearse-group"), "jev-chat");
    await userEvent.selectOptions(screen.getByTestId("rehearse-strategy"), "priority");
    expect(screen.getByTestId("rehearse-summary")).toBeInTheDocument();
    const urls = fetchMock.mock.calls.map((c) => String(c[0]));
    expect(urls.length).toBeGreaterThan(0);
    expect(urls.every((u) => u.includes("/admin/control/effective"))).toBe(true);
  });

  it("Routing: the fallback ladder names its steps, not just a retry count", async () => {
    flow();
    await screen.findByTestId("routing-primer");
    expect(screen.getByText("The backup you named yourself")).toBeInTheDocument();
    expect(screen.getByText("Something cheaper")).toBeInTheDocument();
  });

  it("Routing: settings tab shows a group's condition and each model's SHARE", async () => {
    await config();
    expect(await screen.findByText(/openai \/ gpt-4o-mini/)).toBeInTheDocument();
    expect(screen.getByText("#headers['X-Priority'] == 'high'")).toBeInTheDocument();
    // "w7" was the old render, and a weight means nothing without its siblings. 7 and 3 are 70/30.
    expect(screen.getByText("~70% of traffic")).toBeInTheDocument();
    expect(screen.getByText("~30% of traffic")).toBeInTheDocument();
  });

  it("Routing: settings tab explains why nothing is editable instead of just not offering it", async () => {
    await config();
    expect(await screen.findByText(/could accept your change and the running gateway would carry on ignoring it/i))
      .toBeInTheDocument();
  });

  it("Routing: first-startup leftovers are separated from live settings, and say so", async () => {
    // The honesty fix: these keys read exactly like live routing rules and are ignored on every
    // request. Beside live values they were one more grey line; here they are labelled.
    await config();
    const fold = await screen.findByTestId("routing-seed-only");
    expect(within(fold).getByText(/not live routing/)).toBeInTheDocument();
    expect(within(fold).getByText(/ignored on every request since/i)).toBeInTheDocument();

    await userEvent.click(within(fold).getByRole("button"));
    expect(screen.getByText(/cold-boot seed patterns - not live routing/)).toBeInTheDocument();
  });

  // UX-2 pin ports/retirements, each named:
  //  · THE SEQUENCE PIN → SUCCEEDED by the section-internal (stage, order) pin below — the flow
  //    column is gone; the order lives inside each lifecycle section, still data-never-layout.
  //  · PHASE-SPLIT → RETIRED with its layout: the model-marker flow no longer exists; stage
  //    membership renders in the detail's meta line (covered in guardrailsCalm.test.tsx).
  //  · disabled-routing (ghosts/threads/chainbar) → RETIRED with its layout; its successor is
  //    Off-section membership + the start-monitoring action below.
  //  · M-REGEX-BADGED and live-save → PORTED (below).

  it("Guardrails SEQUENCE SUCCESSOR: rows inside a section render in the DATA's (stage, order)", async () => {
    renderPage(ControlGuardrails);
    const user = userEvent.setup();
    const enf = await screen.findByTestId("section-enf");
    await user.click(within(enf).getByRole("button", { name: /show all/i }));
    const rows = within(screen.getByTestId("section-enf")).getAllByTestId("rule-row");
    // the fixture array is shuffled; the true chain order must come out — input first, order asc
    expect(rows.map((c) => c.dataset.rule)).toEqual([
      "allowed-models", "max-messages", "blocked-pattern", "secrets",
      "max-response-tokens", "response-blocked-pattern",
    ]);
  });

  it("Guardrails M-REGEX-BADGED (ported): patterns read-only-badged in the detail; a cheap cap stays a real control", async () => {
    renderPage(ControlGuardrails);
    const user = userEvent.setup();
    const enf = await screen.findByTestId("section-enf");
    await user.click(within(enf).getByRole("button", { name: /show all/i }));
    await user.click(within(screen.getByTestId("section-enf"))
      .getAllByTestId("rule-row").find((c) => c.dataset.rule === "blocked-pattern")!);
    const detail = await screen.findByTestId("rule-detail");
    expect(within(detail).getByRole("switch", { name: /blocked-pattern enabled/i })).toBeInTheDocument();
    const patterns = within(detail).getByTestId("regex-readonly");
    expect(patterns).toHaveTextContent(/gateway config/i);
    expect(within(patterns).queryByRole("textbox")).toBeNull();

    // a cheap rule's cap is a real control in ITS detail — now generated from its descriptor
    await user.click(within(screen.getByTestId("section-enf"))
      .getAllByTestId("rule-row").find((c) => c.dataset.rule === "max-messages")!);
    expect(within(await screen.findByTestId("rule-detail"))
      .getByRole("textbox", { name: "max" })).toBeInTheDocument();
  });

  it("Guardrails live-save (ported): the row's state control PUTs the write to the settings endpoint", async () => {
    renderPage(ControlGuardrails);
    const user = userEvent.setup();
    const enf = await screen.findByTestId("section-enf");
    await user.click(within(enf).getByRole("button", { name: /show all/i }));
    const secrets = within(screen.getByTestId("section-enf"))
      .getAllByTestId("rule-row").find((c) => c.dataset.rule === "secrets")!;
    await user.click(within(secrets).getByRole("button", { name: "Mon" }));
    const put = fetchMock.mock.calls.find(([u, init]) =>
      String(u).includes("/admin/control/guardrails/secrets") && (init as RequestInit)?.method === "PUT");
    expect(put).toBeDefined();
    const body = JSON.parse((put![1] as RequestInit).body as string);
    expect(body).toMatchObject({ enabled: true, mode: "monitor" });
  });

  it("Guardrails Off-section successor: a disabled rule lives in Off with one action - start monitoring = enabled+MONITOR", async () => {
    renderPage(ControlGuardrails);
    const user = userEvent.setup();
    const off = await screen.findByTestId("section-off");
    const pii = within(off).getAllByTestId("rule-row").find((c) => c.dataset.rule === "pii")!;
    await user.click(within(pii).getByTestId("start-monitoring"));
    const put = fetchMock.mock.calls.find(([u, init]) =>
      String(u).includes("/admin/control/guardrails/pii") && (init as RequestInit)?.method === "PUT");
    expect(put).toBeDefined();
    expect(JSON.parse((put![1] as RequestInit).body as string))
      .toMatchObject({ enabled: true, mode: "monitor" });
  });

  it("Cache: the live threshold's copy names the actuator flow (reported, not proxied)", async () => {
    renderPage(ControlCache);
    const copy = await screen.findByTestId("threshold-actuator-copy");
    expect(copy).toHaveTextContent("/actuator/env");
    expect(copy).toHaveTextContent("/actuator/refresh");
  });

  it("Cache: the page explains why a chat workload's hit rate is low BY DESIGN", async () => {
    renderPage(ControlCache);
    const user = userEvent.setup();
    await user.click(await screen.findByRole("button", { name: /hit rate looks low/i }));
    expect(screen.getByText(/identical prior conversation/i)).toBeInTheDocument();
    expect(screen.getByText(/the correct result, not a broken cache/i)).toBeInTheDocument();
  });

  it("Budgets: nulls render as uncapped, never as zero", async () => {
    renderPage(ControlBudgets);
    expect(await screen.findByText("Acme")).toBeInTheDocument();
    expect(screen.getAllByText("uncapped").length).toBeGreaterThanOrEqual(2);
    expect(screen.getByText("9000")).toBeInTheDocument();
  });

  it("Budgets: the shared editor prefills the four magnitudes from the effective-read, badges the window read-only, and PUTs the full replace", async () => {
    renderPage(ControlBudgets);
    const user = userEvent.setup();
    await user.click(await screen.findByTestId("edit-limits-Acme"));

    // the four magnitude fields load from the effective-read (async); the window is NOT an editable field
    for (const id of ["RPM limit", "TPM limit", "Budget (USD)", "Concurrency"]) {
      expect(await screen.findByLabelText(id)).toBeInTheDocument();
    }
    expect(screen.getByLabelText("TPM limit")).toHaveValue("9000");     // prefilled from effective_limits.tpm.set
    // M-WINDOW-READONLY: the window renders as a read-only provenance badge, never an editable control
    expect(screen.getByTestId("window-readonly")).toBeInTheDocument();
    expect(screen.queryByLabelText("Budget window")).toBeNull();

    await user.type(screen.getByLabelText("RPM limit"), "42");
    await user.click(screen.getByTestId("save-limits"));

    const put = fetchMock.mock.calls.find(([u, init]) =>
      String(u).includes("/organizations/o1/limits") && (init as RequestInit)?.method === "PUT");
    expect(put).toBeDefined();
    const body = JSON.parse((put![1] as RequestInit).body as string);
    // V21: budget_window is NEVER sent — the API rejects it; the stored column is preserved by
    // not being touched (which retired 2b's thread-it-through-to-avoid-nulling workaround).
    expect(body).toEqual({
      rpm_limit: 42, tpm_limit: 9000, max_budget: null, concurrency_limit: null,
    });
    expect(Object.keys(body)).not.toContain("budget_window");
  });
});

describe("the nav gate (the section 5 ruling + P5c amendment)", () => {
  const base = { accountId: "a", username: "u", workspaces: [] };
  it("ADMIN sees the studio and Control pages; TENANT_ADMIN sees Guardrails + Data retention + Model defaults (P5c, amended by retention-b and D1)", () => {
    const admin = visibleSections({ ...base, role: "ADMIN", orgId: null } as unknown as Me);
    const controlSection = admin.find((s) => s.key === "control");
    expect(controlSection?.pages.map((p) => p.label)).toEqual(
      ["Configuration delivery", "Jev setup", "Quality routing", "Operational readiness", "Capacity & tuning", "Configuration studio", "Canvas", "Routing", "Guardrails", "Budgets & limits", "Cache"]);   // Data retention is org-voiced — ADMIN has no org; Studio leads; Canvas remains the request walkthrough

    // P5c gave the tenant exactly one Control page (Guardrails); retention-b DELIBERATELY adds
    // the second — the tenant's own data-retention page (conscious pin amendment, named). The
    // third, Model defaults (16 Oct 2026, D1), is the tenant's own default model: same ruling,
    // org-voiced, a second conscious amendment.
    const ta = visibleSections({ ...base, role: "TENANT_ADMIN", orgId: "o1" } as unknown as Me);
    expect(ta.find((s) => s.key === "control")?.pages.map((p) => p.label))
      .toEqual(["Guardrails", "Data retention", "Model defaults"]);
  });
});

describe("P5c - the tenant guardrail panel (RESTRICT-ONLY, no-lying-controls)", () => {
  const renderTenant = () => { mockAuth.me = TENANT_ME; return renderPage(ControlGuardrails); };

  it("the role branch: a TENANT_ADMIN gets the tenant panel (tenant-rule cards), not the global flow", async () => {
    renderTenant();
    expect(await screen.findAllByTestId("tenant-rule")).not.toHaveLength(0);
    expect(screen.queryByTestId("gate-card")).toBeNull();     // NOT the operator's flow
    expect(screen.queryByTestId("model-marker")).toBeNull();
  });

  it("M-FLOOR-SHOWN: the floor line reports the OPERATOR's global, distinct from the effective", async () => {
    renderTenant();
    const cards = await screen.findAllByTestId("tenant-rule");
    const maxMsg = cards.find((c) => c.dataset.rule === "max-messages")!;
    // the floor shows the operator ceiling (200); the control below holds the org's tightened 50
    expect(within(maxMsg).getByTestId("floor")).toHaveTextContent("max 200");
    expect((within(maxMsg).getByLabelText(/max cap/i) as HTMLInputElement).value).toBe("50");
  });

  it("M-LOCKED-NO-CONTROLS: a locked rule shows the lock badge and NO editable controls", async () => {
    renderTenant();
    const cards = await screen.findAllByTestId("tenant-rule");
    const secrets = cards.find((c) => c.dataset.rule === "secrets")!;
    expect(within(secrets).getByTestId("locked-badge")).toBeInTheDocument();
    expect(within(secrets).queryByRole("switch")).toBeNull();
    expect(within(secrets).queryAllByRole("button")).toHaveLength(0);
    expect(within(secrets).queryByRole("textbox")).toBeNull();
  });

  it("M-CANT-LOOSEN-UI: an operator-ENFORCED rule forces enable on and disables monitor (can't loosen)", async () => {
    renderTenant();
    const cards = await screen.findAllByTestId("tenant-rule");
    const pii = cards.find((c) => c.dataset.rule === "pii")!;   // global enforce, tighten_only
    expect(within(pii).getByRole("switch", { name: /pii enabled/i })).toBeDisabled();
    expect(within(pii).getByRole("button", { name: "monitor" })).toBeDisabled();
    expect(within(pii).getByRole("button", { name: "enforce" })).toBeEnabled();   // may match/exceed

    // contrast: a MONITOR floor leaves monitor selectable AND enforce (a tighten) available
    const rpii = cards.find((c) => c.dataset.rule === "response-pii")!;
    expect(within(rpii).getByRole("button", { name: "monitor" })).toBeEnabled();
    expect(within(rpii).getByRole("button", { name: "enforce" })).toBeEnabled();
    // and an OFF floor leaves the enable switch free (turning on is a tighten)
    const inj = cards.find((c) => c.dataset.rule === "prompt-injection-heuristic")!;
    expect(within(inj).getByRole("switch", { name: /enabled/i })).toBeEnabled();
  });

  it("M-EFFECTIVE-TRUTH: the effective badge is the clamped truth (enforce for pii, disabled when off)", async () => {
    renderTenant();
    const cards = await screen.findAllByTestId("tenant-rule");
    const pii = cards.find((c) => c.dataset.rule === "pii")!;
    expect(within(pii).getByTestId("effective-badge")).toHaveTextContent("enforce");
    const inj = cards.find((c) => c.dataset.rule === "prompt-injection-heuristic")!;
    expect(inj.dataset.ghost).toBe("true");
    expect(within(inj).getByTestId("effective-badge")).toHaveTextContent("disabled");
  });

  it("M-TENANT-ENDPOINT: a tighten PUTs to the tenant endpoint for the org, with NO tenant_policy field", async () => {
    renderTenant();
    const cards = await screen.findAllByTestId("tenant-rule");
    const user = userEvent.setup();
    const rpii = cards.find((c) => c.dataset.rule === "response-pii")!;   // monitor floor → tighten to enforce
    await user.click(within(rpii).getByRole("button", { name: "enforce" }));
    const put = fetchMock.mock.calls.find(([u, init]) =>
      String(u).includes("/admin/control/guardrails/response-pii/tenant") &&
      (init as RequestInit)?.method === "PUT");
    expect(put).toBeDefined();
    expect(String(put![0])).toContain("org=o1");
    const body = JSON.parse((put![1] as RequestInit).body as string);
    expect(body).toMatchObject({ enabled: true, mode: "enforce" });
    expect(body).not.toHaveProperty("tenant_policy");   // the operator lever is absent from the tenant surface
  });

  it("M-CAP-CEILING: the cap input is bounded by the floor - a raise past it clamps down, never loosens", async () => {
    renderTenant();
    const cards = await screen.findAllByTestId("tenant-rule");
    const user = userEvent.setup();
    const maxMsg = cards.find((c) => c.dataset.rule === "max-messages")!;   // floor 200
    expect(maxMsg).toHaveTextContent("\u2264 200 (floor)");   // the operator floor, as a comparison
    const input = within(maxMsg).getByLabelText(/max cap/i);
    await user.clear(input);
    await user.type(input, "9000");     // try to loosen above the operator ceiling
    await user.tab();                   // commit on blur
    const put = fetchMock.mock.calls.find(([u, init]) =>
      String(u).includes("/admin/control/guardrails/max-messages/tenant") &&
      (init as RequestInit)?.method === "PUT");
    expect(put).toBeDefined();
    const body = JSON.parse((put![1] as RequestInit).body as string);
    expect(body.params.max).toBe(200);   // clamped to the floor, not 9000
  });
});
