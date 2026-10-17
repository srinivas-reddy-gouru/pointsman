import { describe, it, expect, vi, beforeEach, afterEach } from "vitest";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter } from "react-router-dom";

/**
 * V34 surface pins - unclassified becomes visible. Named mutation, proven RED then restored:
 *
 *  - M-UNCLASSIFIED-AS-SERVICE - render an unclassified key with the service badge and the
 *    "unclassified renders as itself" pin reddens. This is the ruling's whole point: service
 *    is a declaration somebody made, unclassified is the honest record that nobody was asked,
 *    and a surface that blurs them undoes the ruling that stamped old keys unclassified.
 *
 * Further pins (structural, no mutation partner): a declared kind offers NO classify
 * affordance; classifying to personal requires naming an account before submit enables; the
 * unclassified count-that-filters bar is present exactly when the debt exists.
 */

vi.mock("@/auth/AuthContext", () => ({
  useAuth: () => ({
    status: "authenticated",
    me: { accountId: "a1", username: "tenant", role: "TENANT_ADMIN", orgId: "org1", workspaces: [] },
  }),
}));

const fetchMock = vi.fn();

function json(status: number, body: unknown) {
  return new Response(JSON.stringify(body), {
    status, headers: { "Content-Type": "application/json" },
  });
}

const base = {
  allowed_models: [], budget_usd: null, rate_limit_rpm: null, rate_limit_tpm: null,
  expires_at: null, created_at: "2026-07-10T00:00:00Z",
};
const PERSONAL = { ...base, id: "kp", key_prefix: "pointsman_test_pp01aa01", label: "meeras",
  kind: "PERSONAL", owner_account_id: "acc-1", owner_username: "meera",
  last_used_at: "2025-08-01T00:00:00Z" };   // long-unused: a forgotten integration's story
const SERVICE = { ...base, id: "ks", key_prefix: "pointsman_test_ss01aa01", label: "integration",
  kind: "SERVICE" };
const UNCLASSIFIED = { ...base, id: "ku", key_prefix: "pointsman_test_uu01aa01", label: "old-one",
  kind: "UNCLASSIFIED" };

function stubWorld(rows: unknown[], opts: { accountsStatus?: number } = {}) {
  fetchMock.mockImplementation((url: string, init: RequestInit = {}) => {
    const method = (init.method ?? "GET").toUpperCase();
    if (url.endsWith("/admin/registry/models")) return Promise.resolve(json(200, []));
    if (url.includes("/admin/organizations/org1/keys") && method === "GET")
      return Promise.resolve(json(200, { items: url.includes("unclassified=true") ? rows.filter(k => (k as { kind: string }).kind === "UNCLASSIFIED") : rows, total: rows.length, page: 0, size: 25, unclassified_total: rows.filter(k => (k as { kind: string }).kind === "UNCLASSIFIED").length }));
    if (url.includes("/admin/users/page") && method === "GET")
      return Promise.resolve(opts.accountsStatus === 403
        ? json(403, { error: { message: "forbidden" } })
        : json(200, { total_items: 2, items: [{ id: "acc-1", username: "meera", role: "ADMIN", enabled: true },
                     { id: "acc-2", username: "raj", role: "ADMIN", enabled: true }] }));
    if (url.includes("/kind") && method === "PUT")
      return Promise.resolve(json(200, { ...UNCLASSIFIED, kind: "PERSONAL", owner_account_id: "acc-2" }));
    return Promise.resolve(json(200, {}));
  });
}

import Keys from "@/pages/connect/Keys";

function renderKeys() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false }, mutations: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}><MemoryRouter><Keys /></MemoryRouter></QueryClientProvider>
  );
}

beforeEach(() => {
  vi.stubGlobal("fetch", fetchMock);
  document.cookie = "XSRF-TOKEN=tok; path=/";
});
afterEach(() => { fetchMock.mockReset(); vi.unstubAllGlobals(); });

describe("each kind renders as itself (M-UNCLASSIFIED-AS-SERVICE)", () => {
  it("personal shows whose it is; service is service; unclassified is NEVER service", async () => {
    stubWorld([PERSONAL, SERVICE, UNCLASSIFIED]);
    renderKeys();

    const personal = await screen.findByTestId("kind-kp");
    expect(personal.textContent).toContain("personal");
    expect(personal.textContent).toContain("bounded by meera");   // whose, since that now bounds it

    expect(screen.getByTestId("kind-ks").textContent).toContain("service");

    const unclassified = screen.getByTestId("kind-ku");
    expect(unclassified.textContent).toContain("unclassified");
    expect(unclassified.textContent).toContain("nobody was asked");
    expect(unclassified.textContent).not.toContain("service");    // the ruling, on screen
  });
});

describe("the classify affordance", () => {
  it("exists for unclassified keys only - a declared kind offers nothing to refuse", async () => {
    stubWorld([PERSONAL, SERVICE, UNCLASSIFIED]);
    renderKeys();
    await screen.findByTestId("kind-kp");

    // exactly ONE classify affordance on this list: the unclassified row's
    expect(screen.getAllByRole("button", { name: /^Classify$/ }).length).toBe(1);
  });

  it("resolving to personal requires naming an account before submit enables", async () => {
    stubWorld([UNCLASSIFIED]);
    renderKeys();
    const user = userEvent.setup();
    await user.click(await screen.findByRole("button", { name: /^Classify$/ }));

    await user.click(screen.getByRole("button", { name: /^Personal/ }));
    const submit = screen.getByTestId("classify-submit");
    expect(submit).toBeDisabled();                     // an owner must be NAMED

    await user.type(screen.getByLabelText("Owner"), "acc-2");
    expect(submit).toBeEnabled();
    await user.click(submit);

    const call = fetchMock.mock.calls.find((c) => String(c[0]).includes("/kind"));
    const body = JSON.parse((call![1] as RequestInit).body as string);
    expect(body.kind).toBe("personal");
    expect(body.owner_account_id).toBe("acc-2");
  });

  it("service needs nobody named - submit enables on the choice alone", async () => {
    stubWorld([UNCLASSIFIED]);
    renderKeys();
    const user = userEvent.setup();
    await user.click(await screen.findByRole("button", { name: /^Classify$/ }));
    await user.click(screen.getByRole("button", { name: /^Service/ }));
    expect(screen.getByTestId("classify-submit")).toBeEnabled();
  });
});

describe("never-used vs long-unused are different stories (M-NEVER-AS-OLD)", () => {
  it("null renders as 'never used'; a date renders as a date - never each other", async () => {
    stubWorld([PERSONAL, SERVICE]);   // PERSONAL: last used 2025-08-01; SERVICE: never used
    renderKeys();

    const longUnused = await screen.findByTestId("last-used-kp");
    expect(longUnused.textContent).not.toContain("never used");
    expect(longUnused.textContent).toMatch(/\d/);              // a real date, the forgotten integration

    const neverUsed = screen.getByTestId("last-used-ks");
    expect(neverUsed.textContent).toContain("never used");     // the mistaken provisioning
  });
});

describe("the debt is countable (the count-that-filters)", () => {
  it("shows the unclassified count with the consequence copy, and filters on demand", async () => {
    stubWorld([PERSONAL, SERVICE, UNCLASSIFIED]);
    renderKeys();
    const user = userEvent.setup();

    const bar = await screen.findByTestId("unclassified-bar");
    expect(bar.textContent).toContain("1 key is unclassified");
    expect(bar.textContent).toContain("stops working when its");   // the consequence, where a classifier reads

    await user.click(screen.getByRole("button", { name: /Show unclassified only/ }));
    expect(screen.queryByTestId("kind-kp")).not.toBeInTheDocument();
    expect(screen.getByTestId("kind-ku")).toBeInTheDocument();
  });

  it("no debt, no bar", async () => {
    stubWorld([PERSONAL, SERVICE]);
    renderKeys();
    await screen.findByTestId("kind-kp");
    expect(screen.queryByTestId("unclassified-bar")).not.toBeInTheDocument();
  });
});
