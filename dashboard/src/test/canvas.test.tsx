import { describe, expect, it, vi, beforeEach } from "vitest";
import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";

/**
 * Control > Canvas - the pipeline home and its probe.
 *
 * <p>Two families of pin here. The HONESTY family: the footnote that the probe sends nothing (with
 * its one server-side exception named), the unknown chips on the stages that cannot be checked,
 * and the dry run being the server's answer, not a client simulation. And the FIDELITY family: the
 * refusal preview in the limits drawer must match the gateway's real wire shape - the test quotes
 * {@code GatewayExceptionHandler.handleRateLimitDenied} - because the design pitch for this very
 * page sketched a refusal that was wrong twice ({@code budget_exceeded} as the type; the real cap
 * refusal is {@code rate_limit_error}/{@code rate_limit_exceeded}, and {@code budget_exhausted} is
 * the separate 402). A mockup drifting into the product unpinned is the fixture-shape bug wearing
 * a new coat.
 */

const { effectiveMock, dryRunMock, providersMock, modelsMock, stateMock, orgsMock,
        keysListMock, effLimitsMock } = vi.hoisted(() => ({
  effectiveMock: vi.fn(), dryRunMock: vi.fn(), providersMock: vi.fn(), modelsMock: vi.fn(),
  stateMock: vi.fn(), orgsMock: vi.fn(), keysListMock: vi.fn(), effLimitsMock: vi.fn(),
}));

vi.mock("@/lib/control", async (orig) => ({
  ...(await orig<typeof import("@/lib/control")>()),
  control: { effective: effectiveMock, dryRun: dryRunMock },
}));
vi.mock("@/lib/registry", async (orig) => ({
  ...(await orig<typeof import("@/lib/registry")>()),
  registrySummary: async () => { const ps = await providersMock(); const ms = await modelsMock(); return { providers:ps.length,enabledProviders:ps.filter((p: { enabled:boolean })=>p.enabled).length,models:ms.length,enabledModels:ms.length,runtimeModels:ms.length,runtimeTools:ms.filter((m:{ capabilities?:{ features?:string[] } })=>m.capabilities?.features?.includes("tools")).length,missingCredentials:0,registryVersion:1 }; },
  providers: { page: async () => ({items:await providersMock(),total:(await providersMock()).length}) },
  models: { list: modelsMock },
}));
vi.mock("@/lib/bandit", async (orig) => ({
  ...(await orig<typeof import("@/lib/bandit")>()),
  bandit: { page: stateMock },
}));
vi.mock("@/lib/hierarchy", async (orig) => ({
  ...(await orig<typeof import("@/lib/hierarchy")>()),
  hierarchy: { orgs: orgsMock, effectiveLimits: effLimitsMock },
}));
vi.mock("@/lib/keys", async (orig) => ({
  ...(await orig<typeof import("@/lib/keys")>()),
  keys: { page: async () => ({ items:await keysListMock(),total:(await keysListMock()).length }) },
}));

import Canvas from "@/pages/control/Canvas";

const entry = (key: string, value: unknown) =>
  ({ key, value, source: "yaml", mutability: "refreshable", description: "" });

const CONFIG = {
  routing: [
    entry("pointsman.routing.groups.chat-balanced", {
      strategy: "weighted-random",
      candidates: [
        { provider: "openai", model: "gpt-4o-mini", weight: 3 },
        { provider: "anthropic", model: "claude-haiku-4-5", weight: 1 },
      ],
      downgrade_to: null, when: null, description: null, learned_weights: true,
    }),
  ],
  guardrails: [entry("pointsman.guardrails.enabled", true)],
  budgets: [],
  cache: [entry("pointsman.cache.modalities.text.threshold", 0.92)],
};

const DRY_RUN = {
  rows: [
    { name: "max-length", stage: "input", order: 1, effective_state: "enforce", saw: "original", verdict: "would pass" },
    { name: "pii-monitor", stage: "input", order: 2, effective_state: "monitor", saw: "original", verdict: "would flag" },
  ],
  transforms: [],
};

function renderPage(url = "/control/canvas") {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}>
      <MemoryRouter initialEntries={[url]}><Canvas /></MemoryRouter>
    </QueryClientProvider>,
  );
}

beforeEach(() => {
  for (const m of [effectiveMock, dryRunMock, providersMock, modelsMock, stateMock, orgsMock,
                   keysListMock, effLimitsMock]) m.mockReset();
  effectiveMock.mockResolvedValue(CONFIG);
  dryRunMock.mockResolvedValue(DRY_RUN);
  providersMock.mockResolvedValue([
    { id: "p1", name: "openai", enabled: true, credential_resolves: true },
    { id: "p2", name: "anthropic", enabled: true, credential_resolves: true },
  ]);
  modelsMock.mockResolvedValue([
    { id: "m1", model_id: "gpt-4o-mini", capabilities: { features: ["tools"] } },
    { id: "m2", model_id: "claude-haiku-4-5", capabilities: null },
  ]);
  stateMock.mockResolvedValue({
    enabled: true, fetched: true, version: 412, fetched_at: null, age_seconds: 2,
    poll_interval_ms: 10_000, workloads: [], lints_key_count: 0,
  });
  orgsMock.mockResolvedValue({
    items: [{ id: "org-acme", name: "Acme Corp", keys_count: 3 }], total_items: 1,
  });
  keysListMock.mockResolvedValue([
    { id: "key-1", key_prefix: "sk-live-a3f2", label: "search-prod", kind: "SERVICE" },
  ]);
  effLimitsMock.mockResolvedValue({
    rpm: { set: null, effective: 1200, ceiling: 1200, ceiling_source: "org" },
    tpm: { set: null, effective: null, ceiling: null, ceiling_source: null },
    budget_usd: { set: 250, effective: 250, ceiling: 5000, ceiling_source: "org" },
    concurrency: { set: null, effective: null, ceiling: null, ceiling_source: null },
  });
});

describe("the pipeline", () => {
  it("pauses the conceptual signals without tracing or sending the message", async () => {
    renderPage();
    await screen.findByTestId("pipeline");
    const map = screen.getByRole("region", { name: "Request journey" });
    expect(map).toHaveTextContent("not live traffic");
    await userEvent.click(screen.getByRole("button", { name: "Pause signal animation" }));
    expect(map).toHaveAttribute("data-motion", "false");
    expect(dryRunMock).not.toHaveBeenCalled();
    await userEvent.click(screen.getByTestId("stage-route"));
    expect(screen.getByTestId("stage-panel")).toHaveTextContent("Open Routing");
    expect(dryRunMock).not.toHaveBeenCalled();
  });

  it("renders all nine stages in journey order, with live vitals", async () => {
    renderPage();
    const pipeline = await screen.findByTestId("pipeline");
    const names = within(pipeline).getAllByRole("button").map((b) => b.textContent);
    expect(names[0]).toContain("Identity");
    expect(names[8]).toContain("Learn");
    expect(names).toHaveLength(9);
    // vitals are the queries' real numbers, not decoration
    expect(await within(pipeline).findByText("2/2 enabled")).toBeInTheDocument();
    expect(within(pipeline).getByText("1 groups")).toBeInTheDocument();
    expect(await within(pipeline).findByText("v412")).toBeInTheDocument();
  });

  it("names the gateway policy dry run and promises only that no provider call is made", async () => {
    renderPage();
    expect(await screen.findByText(/No provider call.*includes a gateway policy dry run/)).toBeInTheDocument();
    expect(screen.getByText(/the server's\s+own dry run/)).toBeInTheDocument();
  });

  it("shows no verdict chips before a trace - an untraced pipeline claims nothing", async () => {
    renderPage();
    await screen.findByTestId("pipeline");
    expect(screen.queryByTestId("verdict-route")).toBeNull();
  });
});

describe("tracing", () => {
  async function trace() {
    renderPage();
    await screen.findByTestId("pipeline");
    await screen.findByText("2/2 enabled");   // config + providers loaded
    await userEvent.type(screen.getByTestId("probe-model"), "chat-balanced");
    await userEvent.click(screen.getByTestId("probe-trace"));
  }

  it("sends the probe's message through the real dry run, and renders the server's verdicts verbatim", async () => {
    await trace();
    expect(dryRunMock).toHaveBeenCalledWith([
      { role: "user", content: "Summarize our Q3 incident report in three bullets." },
    ]);
    expect((await screen.findByTestId("verdict-guardrails")).textContent).toMatch(/2 rules pass/);

    await userEvent.click(screen.getByTestId("stage-guardrails"));
    const panel = screen.getByTestId("stage-panel");
    expect(within(panel).getByText("would pass")).toBeInTheDocument();
    expect(within(panel).getByText("would flag")).toBeInTheDocument();
  });

  it("identity still says 'cannot be checked here' after a trace - traced is not verified", async () => {
    await trace();
    expect((await screen.findByTestId("verdict-identity")).textContent).toBe("cannot be checked here");
  });

  it("walks the routing config and shows the walkthrough in the route drawer", async () => {
    await trace();
    await screen.findByTestId("verdict-route");
    await userEvent.click(screen.getByTestId("stage-route"));
    const panel = screen.getByTestId("stage-panel");
    expect(within(panel).getByText(/is a GROUP, not a single model/)).toBeInTheDocument();
  });
});

describe("the limits drawer", () => {
  async function openGates() {
    renderPage();
    await screen.findByTestId("pipeline");
    await userEvent.click(screen.getByTestId("stage-limits"));
    await userEvent.selectOptions(screen.getByTestId("gates-org"), "org-acme");
    await screen.findByRole("option", { name: "search-prod" });
    await userEvent.selectOptions(screen.getByTestId("gates-key"), "key-1");
    await screen.findByTestId("gate-budget_usd");
  }

  it("labels which level binds each metric from the server's own numbers, never a recomputed min", async () => {
    await openGates();
    expect(screen.getByTestId("gate-budget_usd").textContent).toContain("the key's own cap");
    expect(screen.getByTestId("gate-rpm").textContent).toContain("the org ceiling");
    expect(screen.getByTestId("gate-tpm").textContent).toContain("uncapped");
  });

  it("REFUSAL-SHAPE: the preview matches GatewayExceptionHandler.handleRateLimitDenied exactly", async () => {
    /*
     * Pinned against gateway/src/main/java/.../api/GatewayExceptionHandler.java: a cap firing is
     * HTTP 429 with the OpenAI-compatible envelope - type rate_limit_error, code
     * rate_limit_exceeded, message "Rate limit exceeded on <dimension> (<scope> scope)." - plus
     * Retry-After and X-RateLimit-Dimension headers. If the server's shape changes, this test is
     * the tripwire that keeps the preview from becoming a confident lie about the wire.
     */
    await openGates();
    const preview = screen.getByTestId("refusal-preview").textContent!;
    expect(preview).toContain("HTTP/1.1 429 Too Many Requests");
    expect(preview).toContain("X-RateLimit-Dimension: budget");
    expect(preview).toContain("Retry-After:");
    expect(preview).toContain('"type":"rate_limit_error"');
    expect(preview).toContain('"code":"rate_limit_exceeded"');
    expect(preview).toContain("Rate limit exceeded on budget");
    // The pitch's mistake, kept out for good:
    expect(preview).not.toContain("budget_exceeded");
  });

  it("switching the metric switches the previewed dimension", async () => {
    await openGates();
    await userEvent.click(screen.getByTestId("gate-rpm"));
    expect(screen.getByTestId("refusal-preview").textContent).toContain("X-RateLimit-Dimension: rpm");
  });

  it("an uncapped metric previews nothing - no gate, no refusal to show", async () => {
    await openGates();
    await userEvent.click(screen.getByTestId("gate-tpm"));
    expect(screen.queryByTestId("refusal-preview")).toBeNull();
    expect(screen.getByText(/no gate to preview/i)).toBeInTheDocument();
  });
});

describe("the shareable probe", () => {
  it("a ?trace=1 link arrives already traced, with the stage panel open", async () => {
    // "Look what our config does to this request" as a link, not a screenshot and three
    // sentences. Params seed state; the sim derives; the dry run fires off the seeded snapshot.
    renderPage("/control/canvas?model=chat-balanced&task=chat&message=hi&trace=1&stage=route");
    expect((await screen.findByTestId("verdict-route"))).toBeInTheDocument();
    expect(dryRunMock).toHaveBeenCalledWith([{ role: "user", content: "hi" }]);
    const panel = screen.getByTestId("stage-panel");
    // the sim derives from config, which lands after first paint - so the walkthrough is awaited
    expect(await within(panel).findByText(/is a GROUP, not a single model/)).toBeInTheDocument();
    // and the bar reflects what was traced, ready to edit
    expect(screen.getByTestId("probe-model")).toHaveValue("chat-balanced");
  });

  it("a link without trace=1 arrives untraced - a URL param never runs anything by surprise", async () => {
    renderPage("/control/canvas?model=chat-balanced&stage=guardrails");
    await screen.findByTestId("pipeline");
    expect(screen.queryByTestId("verdict-route")).toBeNull();
    expect(dryRunMock).not.toHaveBeenCalled();
    // the stage param still opens the panel - that is navigation, not execution
    expect(screen.getByTestId("stage-panel")).toBeInTheDocument();
  });
});

describe("first run", () => {
  it("appears on a fresh gateway with only the verifiable steps checked", async () => {
    providersMock.mockResolvedValue([]);
    modelsMock.mockResolvedValue([]);
    renderPage();
    const strip = await screen.findByTestId("first-run");
    expect(within(strip).getByText("Connect a provider")).toBeInTheDocument();
    expect(within(strip).getByText("Send the first request")).toBeInTheDocument();
  });

  it("stays hidden once provider, model and a key exist", async () => {
    renderPage();
    await screen.findByTestId("pipeline");
    expect(screen.queryByTestId("first-run")).toBeNull();
  });
});


describe("trace snapshot consistency", () => {
  it("retains the traced tool requirement until the operator traces again", async () => {
    renderPage();
    await screen.findByText("2/2 enabled");
    await userEvent.click(screen.getByTestId("probe-trace"));
    const before = (await screen.findByTestId("verdict-capability")).textContent;
    await userEvent.click(screen.getByTestId("probe-tools"));
    expect(screen.getByTestId("verdict-capability").textContent).toBe(before);
    expect(screen.getByRole("status")).toHaveTextContent("Inputs changed");
    await userEvent.click(screen.getByTestId("probe-trace"));
    expect(screen.queryByText(/Inputs changed/)).not.toBeInTheDocument();
    expect(screen.getByTestId("verdict-capability").textContent).not.toBe(before);
  });
});
