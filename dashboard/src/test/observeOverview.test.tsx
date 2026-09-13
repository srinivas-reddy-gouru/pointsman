/**
 * Observe → Overview (P4b): renders the shaped data as the instrument; degrades to the
 * designed not-configured state (never a broken chart); non-ADMIN sees the operator-only
 * explanation (cosmetic — the server 403 is the real gate); chart colors come from the
 * design constants (the one blue; aurora never as data colors).
 *
 * Mutation: render charts on available:false (drop the degradation branch) → reddens.
 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { render, screen } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import Overview from "@/pages/observe/Overview";

const me = { accountId: "a1", username: "admin", role: "ADMIN", orgId: null, workspaces: [] };
vi.mock("@/auth/AuthContext", () => ({ useAuth: () => ({ status: "authenticated", me }) }));

const fetchMock = vi.fn();
function json(status: number, body: unknown) {
  return new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });
}

const HEALTHY = {
  available: true, reason: null, window_minutes: 60,
  request_rate_per_min: [{ t: 1760000000, v: 12.5 }, { t: 1760000060, v: 14.0 }],
  latency_ms: {
    p50: [{ t: 1760000000, v: 120 }], p95: [{ t: 1760000000, v: 480 }], p99: [{ t: 1760000000, v: 900 }],
  },
  error_rate_pct: [{ t: 1760000000, v: 0.5 }],
  cache: { hit_rate_pct: 42, hits: 21, misses: 29, cost_saved_usd: 0.1234 },
  spend: { window_usd: 0.5678, by_model: [{ model: "gpt-4o", usd: 0.5 }] },
  bandit: { decisions: 17, rewards_delivered: 15, params_age_seconds: 42 },
};

function renderPage() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(<QueryClientProvider client={qc}><Overview /></QueryClientProvider>);
}

beforeEach(() => {
  vi.stubGlobal("fetch", fetchMock);
  document.cookie = "XSRF-TOKEN=tok; path=/";
  me.role = "ADMIN";
});
afterEach(() => { fetchMock.mockReset(); vi.unstubAllGlobals(); });

describe("the instrument (available)", () => {
  it("renders the golden stats and THE differentiator row from the shaped data", async () => {
    fetchMock.mockResolvedValue(json(200, HEALTHY));
    renderPage();
    expect(await screen.findByText("14.0")).toBeInTheDocument();        // latest request rate
    expect(screen.getByText("480")).toBeInTheDocument();                 // p95 latest
    expect(screen.getByText("42")).toBeInTheDocument();                  // cache hit rate
    const row = screen.getByTestId("differentiator-row");
    expect(row).toHaveTextContent("$0.1234");                            // cost saved — the signature
    expect(row).toHaveTextContent("21 hits | 29 misses");
    expect(row).toHaveTextContent("17");                                 // bandit decisions
    expect(row).toHaveTextContent("15 rewards delivered");
  });
});

describe("honest degradation (the designed absent state)", () => {
  it("available:false -> the not-configured card with the enable path, and NO charts", async () => {
    fetchMock.mockResolvedValue(json(200, {
      available: false, reason: "Prometheus at http://localhost:9090 is unreachable", window_minutes: 0,
      request_rate_per_min: null, latency_ms: null, error_rate_pct: null, cache: null, spend: null, bandit: null,
    }));
    renderPage();
    const card = await screen.findByTestId("metrics-unavailable");
    expect(card).toHaveTextContent(/metrics backend unavailable/i);
    expect(card).toHaveTextContent(/docker compose|prometheus\.url/i);   // direction, not mood
    expect(screen.queryByTestId("differentiator-row")).not.toBeInTheDocument();
    expect(screen.queryByText(/request rate/i)).not.toBeInTheDocument(); // no broken stat cards
  });

  it("non-ADMIN sees the operator-only explanation and fires NO metrics fetch", async () => {
    me.role = "TENANT_ADMIN";
    renderPage();
    expect(await screen.findByTestId("metrics-unavailable")).toHaveTextContent(/operator's view/i);
    expect(fetchMock).not.toHaveBeenCalled();
  });
});

describe("chart color discipline", () => {
  it("the source uses the one blue + inks - never aurora tokens as data colors", async () => {
    const { readFileSync } = await import("node:fs");
    const { resolve } = await import("node:path");
    const src = readFileSync(resolve(process.cwd(), "src/pages/observe/Overview.tsx"), "utf8");
    expect(src).toContain('const BLUE = "var(--color-primary)"');
    expect(src).not.toMatch(/aurora-(sky|mint|violet)/);
  });
});

describe("fetch failures and missing samples", () => {
  it("does not describe an HTTP failure as unconfigured Prometheus, and can retry", async () => {
    const user = (await import("@testing-library/user-event")).default.setup();
    fetchMock.mockResolvedValue(json(503, {}));
    renderPage();
    expect(await screen.findByRole("alert")).toHaveTextContent("Could not refresh gateway metrics");
    expect(screen.queryByTestId("metrics-unavailable")).not.toBeInTheDocument();
    fetchMock.mockResolvedValue(json(200, HEALTHY));
    await user.click(screen.getByRole("button", { name: "Try again" }));
    expect(await screen.findByText("14.0")).toBeInTheDocument();
  });
  it("keeps a prior result visible but explicitly stale when refresh fails", async () => {
    const user = (await import("@testing-library/user-event")).default.setup();
    fetchMock.mockResolvedValue(json(200, HEALTHY));
    renderPage();
    await screen.findByText("14.0");
    fetchMock.mockResolvedValue(json(503, {}));
    await user.click(screen.getByRole("button", { name: "Refresh" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("may be out of date");
    expect(screen.getByText("14.0")).toBeInTheDocument();
  });
  it("does not turn missing cost or learning observations into measured zeros", async () => {
    fetchMock.mockResolvedValue(json(200, { ...HEALTHY, cache: null, bandit: null }));
    renderPage();
    expect(await screen.findAllByText("Unavailable")).toHaveLength(2);
    expect(screen.queryByText("$0.0000")).not.toBeInTheDocument();
  });
});
