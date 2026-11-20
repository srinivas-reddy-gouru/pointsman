/**
 * Observe → Analytics (Phase B): tabs render from shaped data; empty windows render the
 * honest empty state (never broken charts); the cache dollar figure is ALWAYS labeled an
 * estimate (the Q3(a) pin); the key dimension renders label+prefix, never raw UUIDs; and
 * the P4b color pin extends here — no aurora as data colors.
 *
 * Mutation M-UNLABELED: drop the estimate label → the label pin reddens.
 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import Analytics from "@/pages/observe/Analytics";

const me = { accountId: "a1", username: "ta", role: "TENANT_ADMIN", orgId: "org1", workspaces: [] };
vi.mock("@/auth/AuthContext", () => ({ useAuth: () => ({ status: "authenticated", me }) }));

const fetchMock = vi.fn();
function json(status: number, body: unknown) {
  return new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });
}

const SERIES = [
  { t: 1760000000, requests: 10, failures: 1, spend: 0.05, tokens: 300,
    prompt_tokens: 150, completion_tokens: 150, mean_latency_ms: 120, p50_latency_ms: 90, p95_latency_ms: 480 },
  { t: 1760003600, requests: 52, failures: 0, spend: 0.06, tokens: 340,
    prompt_tokens: 170, completion_tokens: 170, mean_latency_ms: 130, p50_latency_ms: 95, p95_latency_ms: 470 },
];
const OVERVIEW = {
  window_hours: 24, bucket_unit: "hour",
  series: SERIES,
  totals: { requests: 62, failures: 1, success_rate_pct: 90, spend: 0.05, tokens: 300,
            mean_latency_ms: 120.4, p95_latency_ms: 480.2 },
  prior_totals: null as unknown,   // empty prior window → NO chips (the honesty pin)
};
// a MEANINGFUL prior (requests ≥ 10): every chip renders its percentage with the ruled
// direction — requests ▲ ok, success ▼ danger, spend ▲ danger, p95 ▲ danger, tokens ▲ ok.
const OVERVIEW_WITH_PRIOR = {
  ...OVERVIEW,
  prior_totals: { requests: 31, failures: 0, success_rate_pct: 95, spend: 0.025, tokens: 150,
                  mean_latency_ms: 100, p95_latency_ms: 400 },
};
// THE PIN: a tiny prior (3 requests) makes every ratio absurd — chips must say
// "new traffic window", never a bare huge percentage ("1975%" can never render again).
const OVERVIEW_TINY_PRIOR = {
  ...OVERVIEW,
  prior_totals: { requests: 3, failures: 0, success_rate_pct: 100, spend: 0.002, tokens: 20,
                  mean_latency_ms: null, p95_latency_ms: null },
};
const EMPTY_OVERVIEW = { ...OVERVIEW, series: [], totals: { ...OVERVIEW.totals, requests: 0 } };
const GROUP_MODEL = [{
  value: "gpt-4o", requests: 8, failures: 1, success_rate_pct: 87.5,
  prompt_tokens: 150, completion_tokens: 150, cost: 0.05, avg_tokens: 42.9,
  mean_latency_ms: 120, p95_latency_ms: 480, last_seen: "2026-07-12T10:00:00Z",
  spark: [[1760000000, 4], [1760003600, 4]],
}];
const GROUP_KEY = [{ ...GROUP_MODEL[0], value: "6527275f-8285-4696-b37e-5b0af36aecc9" }];
const CACHE = {
  hits: 4, misses: 6, hit_rate_pct: 40,
  hit_mean_latency_ms: 6, miss_mean_latency_ms: 240,
  series: [{ t: 1760000000, hits: 4, misses: 6 }],
  saved_estimate_usd: 0.1234,
};
const MODELS = [{
  id: "m1", provider_name: "mockai", model_id: "gpt-4o", aliases: [],
  input_per1k: 0.005, output_per1k: 0.015, context_window: null, max_output: null,
  capabilities: null, fallback_model: null, routing_patterns: null, enabled: true,
  deprecated_at: null, tags: null, lifecycle: "ACTIVE", retirement_date: null,
  successor_model: null, family: null, created_at: "2026-07-01T00:00:00Z", updated_at: "2026-07-01T00:00:00Z",
}];
const KEYS = [{
  id: "6527275f-8285-4696-b37e-5b0af36aecc9", key_prefix: "a5d6d9d5", label: "checkout-bot",
  allowed_models: [], budget_usd: null, rate_limit_rpm: null, rate_limit_tpm: null,
  expires_at: null, created_at: "2026-07-01T00:00:00Z",
}];

function stub(overview = OVERVIEW) {
  fetchMock.mockImplementation((url: string) => {
    if (url.includes("/analytics/overview")) return Promise.resolve(json(200, overview));
    if (url.includes("/analytics/groupby") && url.includes("dimension=key")) return Promise.resolve(json(200, GROUP_KEY));
    if (url.includes("/analytics/groupby")) return Promise.resolve(json(200, GROUP_MODEL));
    if (url.includes("/analytics/cache")) return Promise.resolve(json(200, CACHE));
    if (url.includes("/analytics/errors")) return Promise.resolve(json(200,
      { series: [], by_type: [{ key: "rate_limit_exceeded", count: 3 }], by_status: [{ key: "429", count: 3 }], by_model: [{ key: "gpt-4o", count: 3 }] }));
    if (url.includes("/keys/labels")) return Promise.resolve(json(200,KEYS));
    if (url.includes("/admin/organizations") && url.includes("/keys")) return Promise.resolve(json(200, { items: KEYS }));
    if (url.includes("/admin/registry/models")) return Promise.resolve(json(200, MODELS));
    return Promise.resolve(json(200, []));
  });
}

function renderPage() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(<QueryClientProvider client={qc}><Analytics /></QueryClientProvider>);
}

beforeEach(() => {
  vi.stubGlobal("fetch", fetchMock);
  document.cookie = "XSRF-TOKEN=tok; path=/";
  stub();
});
afterEach(() => { fetchMock.mockReset(); vi.unstubAllGlobals(); });

describe("the Analytics tabs", () => {
  it("Overview renders the totals + the group-by workhorse from shaped data", async () => {
    renderPage();
    expect(await screen.findByText("90.0%")).toBeInTheDocument();       // success rate
    const values = screen.getAllByTestId("kpi-value").map((el) => el.textContent);
    expect(values).toContain("$0.050");                                 // spend (compact)
    expect(values).toContain("480 ms");                                 // p95 number + spaced unit
    expect((await screen.findAllByText("gpt-4o")).length).toBeGreaterThan(0);   // the table
  });

  it("an empty window renders the honest empty state, never broken charts", async () => {
    stub(EMPTY_OVERVIEW);
    renderPage();
    const empty = await screen.findByTestId("analytics-empty");
    expect(empty).toHaveTextContent(/no traffic in this window/i);
    expect(screen.queryByText("Success rate")).not.toBeInTheDocument();
  });

  it("Cache: the hit rate carries the multi-turn caveat, so a low rate is not read as a fault", async () => {
    renderPage();
    const user = userEvent.setup();
    await user.click(await screen.findByRole("tab", { name: /cache/i }));
    const caveat = await screen.findByTestId("cache-multiturn-caveat");
    expect(caveat).toHaveTextContent(/identical prior conversation/i);
    expect(caveat).toHaveTextContent(/working, not failing/i);
  });

  it("Cache: the spend estimate says which way it errs when cache rates are undeclared", async () => {
    renderPage();
    const user = userEvent.setup();
    await user.click(await screen.findByRole("tab", { name: /cache/i }));
    // The fallback prices cached tokens at the full input rate, so the figure OVERSTATES.
    // Saying "estimated" without saying which direction is the misreading this prevents.
    expect(screen.getByTestId("cache-estimate-label")).toHaveTextContent(/generous end of the range/i);
  });

  it("Cache: the dollar figure is NEVER unlabeled (Q3(a) - M-UNLABELED's target), the delta beside it", async () => {
    renderPage();
    const user = userEvent.setup();
    await user.click(await screen.findByRole("tab", { name: /cache/i }));
    expect(await screen.findByText("~$0.123")).toBeInTheDocument();
    expect(screen.getByTestId("cache-estimate-label"))
        .toHaveTextContent(/estimated at current prices/i);
    // the estimate-free number: miss mean − hit mean = 234ms (number + spaced unit)
    const values = screen.getAllByTestId("kpi-value").map((el) => el.textContent);
    expect(values).toContain("234 ms");
  });

  it("Errors: the breakdown carries the grammar", async () => {
    renderPage();
    const user = userEvent.setup();
    await user.click(await screen.findByRole("tab", { name: /errors/i }));
    expect((await screen.findAllByText("rate_limit_exceeded")).length).toBeGreaterThan(0);
  });

  it("the key dimension renders label + prefix, never a raw UUID", async () => {
    renderPage();
    await screen.findAllByText("gpt-4o");
    const user = userEvent.setup();
    await user.click(screen.getByLabelText(/group by/i));
    await user.click(await screen.findByRole("option", { name: /api key/i }));
    expect(await screen.findByText(/checkout-bot \| a5d6d9d5.../)).toBeInTheDocument();
    expect(screen.queryByText("6527275f-8285-4696-b37e-5b0af36aecc9")).not.toBeInTheDocument();
  });

  it("chips: an EMPTY prior window renders NO chips - never '+\u221e%'", async () => {
    renderPage();   // OVERVIEW carries prior_totals: null
    await screen.findByText("90.0%");
    expect(screen.queryAllByTestId("delta-chip")).toHaveLength(0);
  });

  it("chips THE PIN: a tiny prior renders 'new traffic window' on every card - never a bare huge %", async () => {
    stub(OVERVIEW_TINY_PRIOR);
    renderPage();   // prior has 3 requests; current 62 → a bare chip would scream "1966%"
    await screen.findByText("90.0%");
    const chips = screen.getAllByTestId("delta-chip");
    expect(chips).toHaveLength(6);   // + cost per 1k tokens
    for (const c of chips) {
      expect(c).toHaveTextContent("new traffic window");
      expect(c.textContent).not.toMatch(/%/);
    }
  });

  it("chip direction semantics (prototype-ruled): requests/tokens \u25b2 ok, spend/p95 \u25b2 danger, success \u25bc danger", async () => {
    stub(OVERVIEW_WITH_PRIOR);
    renderPage();
    await screen.findByText("90.0%");
    const chips = screen.getAllByTestId("delta-chip");
    // card order: requests, success, spend, p95, tokens, cost per 1k tokens
    expect(chips).toHaveLength(6);
    expect(chips[0].dataset.tone).toContain("ok");        // requests UP (62 vs 31): good
    expect(chips[1].dataset.tone).toContain("danger");    // success DOWN (90 vs 95): bad
    expect(chips[2].dataset.tone).toContain("danger");    // spend UP (0.05 vs 0.025): bad
    expect(chips[3].dataset.tone).toContain("danger");    // p95 UP (480 vs 400): bad
    expect(chips[4].dataset.tone).toContain("ok");        // tokens UP (300 vs 150): good
    // Unit cost: spend and tokens both doubled, so the RATE is unchanged - which is the whole
    // point of the card. Raw spend "doubling" and unit cost "flat" are both true and only the
    // second one tells you the gateway did not get more expensive.
    expect(chips[5].dataset.tone).toBeDefined();
  });

  it("unit cost holds traffic constant, which raw spend cannot", async () => {
    stub(OVERVIEW_WITH_PRIOR);
    renderPage();
    await screen.findByText("90.0%");
    // 0.05 over 300 tokens = $0.000167 per 1k. The card must divide, not restate spend.
    expect(screen.getByText("Cost per 1k tokens")).toBeInTheDocument();
    expect(screen.getByTestId("unit-cost-note"))
      .toHaveTextContent(/as the model mix, prices and cache hit rate move/i);
  });

  it("the differentiator strip: ledger-true, and the payback carries its 'est.' label", async () => {
    renderPage();
    await screen.findByText("90.0%");
    const strip = await screen.findByTestId("differentiator-strip");
    expect(strip).toHaveTextContent(/est\. at current prices/);   // the ~ label rule, inline
    expect(strip).toHaveTextContent(/model/);                      // the org-scoped tail
    expect(strip.textContent).not.toMatch(/learning decisions/);   // decision counts are NOT org-scopable
  });

  it("the workhorse table splits tokens in/out (prototype columns)", async () => {
    renderPage();
    await screen.findAllByText("gpt-4o");
    expect(screen.getByRole("columnheader", { name: "Tokens in" })).toBeInTheDocument();
    expect(screen.getByRole("columnheader", { name: "Tokens out" })).toBeInTheDocument();
    expect(screen.getByRole("columnheader", { name: "Trend" })).toBeInTheDocument();
  });

  it("color discipline: the one blue for data; aurora never (the P4b pin, extended)", async () => {
    const { readFileSync } = await import("node:fs");
    const { resolve } = await import("node:path");
    const src = readFileSync(resolve(process.cwd(), "src/pages/observe/Analytics.tsx"), "utf8");
    expect(src).toContain('const BLUE = "var(--color-primary)"');
    expect(src).not.toMatch(/aurora-(sky|mint|violet)/);
  });
});
