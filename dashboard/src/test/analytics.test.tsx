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

const OVERVIEW = {
  window_hours: 24, bucket_unit: "hour",
  series: [{ t: 1760000000, requests: 10, failures: 1, spend: 0.05, tokens: 300 }],
  totals: { requests: 10, failures: 1, success_rate_pct: 90, spend: 0.05, tokens: 300,
            mean_latency_ms: 120.4, p95_latency_ms: 480.2 },
};
const EMPTY_OVERVIEW = { ...OVERVIEW, series: [], totals: { ...OVERVIEW.totals, requests: 0 } };
const GROUP_MODEL = [{
  value: "gpt-4o", requests: 8, failures: 1, success_rate_pct: 87.5,
  prompt_tokens: 150, completion_tokens: 150, cost: 0.05, avg_tokens: 42.9,
  mean_latency_ms: 120, p95_latency_ms: 480, last_seen: "2026-07-12T10:00:00Z",
}];
const GROUP_KEY = [{ ...GROUP_MODEL[0], value: "6527275f-8285-4696-b37e-5b0af36aecc9" }];
const CACHE = {
  hits: 4, misses: 6, hit_rate_pct: 40,
  hit_mean_latency_ms: 6, miss_mean_latency_ms: 240,
  series: [{ t: 1760000000, hits: 4, misses: 6 }],
  saved_estimate_usd: 0.1234,
};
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
    if (url.includes("/admin/organizations") && url.includes("/keys")) return Promise.resolve(json(200, KEYS));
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
    expect(screen.getByText("$0.0500")).toBeInTheDocument();            // spend
    expect(screen.getByText("480 ms")).toBeInTheDocument();             // p95
    expect(await screen.findByText("gpt-4o")).toBeInTheDocument();      // the table
  });

  it("an empty window renders the honest empty state, never broken charts", async () => {
    stub(EMPTY_OVERVIEW);
    renderPage();
    const empty = await screen.findByTestId("analytics-empty");
    expect(empty).toHaveTextContent(/no traffic in this window/i);
    expect(screen.queryByText("Success rate")).not.toBeInTheDocument();
  });

  it("Cache: the dollar figure is NEVER unlabeled (Q3(a) — M-UNLABELED's target), the delta beside it", async () => {
    renderPage();
    const user = userEvent.setup();
    await user.click(await screen.findByRole("tab", { name: /cache/i }));
    expect(await screen.findByText("~$0.1234")).toBeInTheDocument();
    expect(screen.getByTestId("cache-estimate-label"))
        .toHaveTextContent(/estimated at current prices/i);
    // the estimate-free number: miss mean − hit mean = 234ms
    expect(screen.getByText("234 ms")).toBeInTheDocument();
  });

  it("Errors: the breakdown carries the grammar", async () => {
    renderPage();
    const user = userEvent.setup();
    await user.click(await screen.findByRole("tab", { name: /errors/i }));
    expect((await screen.findAllByText("rate_limit_exceeded")).length).toBeGreaterThan(0);
  });

  it("the key dimension renders label + prefix, never a raw UUID", async () => {
    renderPage();
    await screen.findByText("gpt-4o");
    const user = userEvent.setup();
    await user.click(screen.getByLabelText(/group by/i));
    await user.click(await screen.findByRole("option", { name: /api key/i }));
    expect(await screen.findByText(/checkout-bot · a5d6d9d5…/)).toBeInTheDocument();
    expect(screen.queryByText("6527275f-8285-4696-b37e-5b0af36aecc9")).not.toBeInTheDocument();
  });

  it("color discipline: the one blue for data; aurora never (the P4b pin, extended)", async () => {
    const { readFileSync } = await import("node:fs");
    const { resolve } = await import("node:path");
    const src = readFileSync(resolve(process.cwd(), "src/pages/observe/Analytics.tsx"), "utf8");
    expect(src).toContain('const BLUE = "var(--color-primary)"');
    expect(src).not.toMatch(/aurora-(sky|mint|violet)/);
  });
});
