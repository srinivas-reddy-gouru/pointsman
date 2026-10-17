import { MemoryRouter } from "react-router-dom";
/**
 * Observe → Requests (P4a): the client hits the right params; the page renders the ledger
 * honestly — the failures caveat is ON the page, the detail shows only-present fields, and
 * BOTH trace states are designed (handle+narrative when present; "tracing was not enabled"
 * when null — never an empty field or dead link).
 *
 * Mutation: drop the failures info line (or render a dead trace field for null) → reddens.
 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import Requests from "@/pages/observe/Requests";
import { observe } from "@/lib/observe";

vi.mock("@/auth/AuthContext", () => ({
  useAuth: () => ({
    status: "authenticated",
    me: { accountId: "a1", username: "ta", role: "TENANT_ADMIN", orgId: "org1", workspaces: [] },
  }),
}));

const fetchMock = vi.fn();

function json(status: number, body: unknown) {
  return new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });
}

const ROW_TRACED = {
  id: 1, org_id: "org1", app_id: null, user_id: null, api_key_id: "k-1",
  model: "gpt-4o", provider: "openai", prompt_tokens: 100, completion_tokens: 50,
  total_tokens: 150, cost_usd: 0.0015, cache_hit: false,
  trace_id: "0af7651916cd43dd8448eb211c80319c", created_at: "2026-07-11T12:00:00Z",
  status: 200, error_type: null, latency_ms: 141,
};
const ROW_UNTRACED_HIT = {
  ...ROW_TRACED, id: 2, model: "gpt-4o-mini", cost_usd: 0, cache_hit: true, trace_id: null,
};
// Phase A: a terminal failure — final status, the grammar the client saw, zero billed amounts
const ROW_FAILED = {
  ...ROW_TRACED, id: 3, model: "mock-flaky", provider: null, prompt_tokens: 0,
  completion_tokens: 0, total_tokens: 0, cost_usd: 0, trace_id: "deadbeefdeadbeefdeadbeef00000000",
  status: 503, error_type: "all_allowed_models_unavailable", latency_ms: 512,
};

function pageOf(items: unknown[]) {
  return { items, page: 0, size: 25, total_items: items.length, total_pages: 1 };
}

function renderPage() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(<QueryClientProvider client={qc}><MemoryRouter><Requests /></MemoryRouter></QueryClientProvider>);
}

beforeEach(() => {
  vi.stubGlobal("fetch", fetchMock);
  document.cookie = "XSRF-TOKEN=tok; path=/";
  fetchMock.mockImplementation((url: string) => {
    if (url.includes("/admin/observe/requests")) return Promise.resolve(json(200, pageOf([ROW_TRACED, ROW_UNTRACED_HIT, ROW_FAILED])));
    return Promise.resolve(json(200, []));
  });
});
afterEach(() => { fetchMock.mockReset(); vi.unstubAllGlobals(); });

describe("the observe client", () => {
  it("builds the query from the filters - org always, others only when set", async () => {
    fetchMock.mockResolvedValueOnce(json(200, pageOf([])));
    await observe.requests("org1", { model: "gpt-4o", cache_hit: false, page: 2, size: 10 });
    const url = fetchMock.mock.calls[0][0] as string;
    expect(url).toContain("/admin/observe/requests?");
    expect(url).toContain("org=org1");
    expect(url).toContain("model=gpt-4o");
    expect(url).toContain("cache_hit=false");
    expect(url).toContain("page=2");

    fetchMock.mockResolvedValueOnce(json(200, pageOf([])));
    await observe.requests("org1");
    const bare = fetchMock.mock.calls[1][0] as string;
    expect(bare).not.toContain("model=");
    expect(bare).not.toContain("cache_hit=");
  });
});

describe("the Requests page", () => {
  it("renders success AND failure rows; the caveat narrowed to the pre-auth truth (old text GONE)", async () => {
    renderPage();
    expect(await screen.findByText("gpt-4o")).toBeInTheDocument();
    expect(screen.getByText("$0.001500")).toBeInTheDocument();
    expect(screen.getByText("hit")).toBeInTheDocument();
    // Phase A: the failure row with its error grammar in a danger chip
    expect(screen.getByText(/503 all_allowed_models_unavailable/)).toBeInTheDocument();
    expect(screen.getByText("512 ms")).toBeInTheDocument();
    // the OLD caveat is pinned ABSENT (failures are IN the ledger now)…
    expect(screen.queryByText(/failures and rate-limit rejections appear in metrics and traces/i))
        .not.toBeInTheDocument();
    // …replaced by the narrower truth
    expect(screen.getByText(/pre-auth failures \(bad or missing keys\) appear in metrics and logs/i))
        .toBeInTheDocument();
  });

  it("keeps missing status, usage and cost unknown instead of inventing successful zeroes", async () => {
    fetchMock.mockResolvedValue(json(200, pageOf([{...ROW_TRACED,status:null,total_tokens:null,cost_usd:null}])));
    renderPage();
    expect(await screen.findByText("Unrecorded status")).toBeVisible();
    expect(screen.getAllByText("Unknown")).toHaveLength(2);
    expect(screen.queryByText("$0.000000")).not.toBeInTheDocument();
  });
  it("the status filter sends outcome=failure to the API", async () => {
    fetchMock.mockResolvedValue(json(200, pageOf([ROW_FAILED])));
    await observe.requests("org1", { outcome: "failure" });
    const url = fetchMock.mock.calls.at(-1)![0] as string;
    expect(url).toContain("outcome=failure");
  });

  it("a failure's detail: status + error + latency, NO token/cost lines (only-present rule)", async () => {
    renderPage();
    const user = userEvent.setup();
    await user.click(await screen.findByText("mock-flaky"));
    expect(await screen.findByText(/503 \| all_allowed_models_unavailable/)).toBeInTheDocument();
    expect(screen.getByText("Requested model")).toBeInTheDocument();
    expect(screen.getByText("Latency", { selector: "dt" })).toBeInTheDocument();
    // no invented billed amounts on an error
    expect(screen.queryByText("Tokens", { selector: "dt" })).not.toBeInTheDocument();
    expect(screen.queryByText(/cost/i, { selector: "dt" })).not.toBeInTheDocument();
  });

  it("detail with a trace: the handle + 'the routing narrative lives in this request's trace'", async () => {
    renderPage();
    const user = userEvent.setup();
    await user.click(await screen.findByText("gpt-4o"));
    const handle = await screen.findByTestId("trace-handle");
    expect(handle).toHaveTextContent("0af7651916cd43dd8448eb211c80319c");
    expect(handle).toHaveTextContent(/routing narrative.*lives in this request's trace/i);
    // real spend shown for a provider call
    expect(screen.getByText("$0.001500", { selector: "dd *" })).toBeInTheDocument();
  });

  it("detail without a trace: the honest state - 'tracing was not enabled', no dead link", async () => {
    renderPage();
    const user = userEvent.setup();
    await user.click(await screen.findByText("gpt-4o-mini"));
    const handle = await screen.findByTestId("trace-handle");
    expect(handle).toHaveTextContent(/tracing was not enabled for this request/i);
    expect(handle).not.toHaveTextContent(/routing narrative/i);
    // cache hit → no invented cost
    expect(screen.getByText("$0.000000")).toBeInTheDocument();
  });

  it("only-present scope fields: null app/user render nothing", async () => {
    renderPage();
    const user = userEvent.setup();
    await user.click(await screen.findByText("gpt-4o"));
    expect(await screen.findByText("API key")).toBeInTheDocument();
    expect(screen.queryByText("App")).not.toBeInTheDocument();
    expect(screen.queryByText("User")).not.toBeInTheDocument();
  });
});

describe("request investigation", () => {
  it("opens a request detail using the keyboard", async () => {
    renderPage();
    const user = userEvent.setup();
    const view = await screen.findByRole("button", { name: "View request 1" });
    view.focus();
    await user.keyboard("{Enter}");
    expect(await screen.findByRole("dialog")).toHaveTextContent("Request detail");
    await user.keyboard("{Escape}");
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(view).toHaveFocus();
  });
  it("shows a retryable failure instead of an empty table", async () => {
    fetchMock.mockResolvedValue(json(503, {}));
    renderPage();
    expect(await screen.findByRole("alert")).toHaveTextContent("Could not refresh requests");
    expect(screen.queryByRole("table")).not.toBeInTheDocument();
    expect(screen.queryByText("No requests recorded yet")).not.toBeInTheDocument();
  });
  it("clears a model filter from the empty result", async () => {
    fetchMock.mockImplementation(() => Promise.resolve(json(200, pageOf([]))));
    renderPage();
    const user = userEvent.setup();
    await user.type(screen.getByLabelText("Model"), "missing-model");
    await user.click(await screen.findByRole("button", { name: "Show all requests" }));
    expect(screen.getByLabelText("Model")).toHaveValue("");
    expect(await screen.findByText("No requests recorded yet")).toBeInTheDocument();
  });
});
