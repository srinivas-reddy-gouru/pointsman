/**
 * Slice 1a — the scale-ready hierarchy drill. Pins:
 *  · M-DRILL-NAV: clicking an org row drills into its apps (route push). Mutation: drop onRowClick → red.
 *  · M-USERS-LIVE: the Users column is a live batched count (Slice 1b made it real).
 *  · M-SEARCH-RESET: searching resets to page 0 (else you land on an out-of-range page). Mutation: drop it → red.
 *  · M-SORT-WIRE: a sortable header emits the wire sort key ("name" → "-name" → ""). Non-sortable headers don't.
 *  · M-ROOT-LOCK: a scoped admin's root crumb shows the [your root] lock (cosmetic half of isolation).
 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import type { Me } from "@/lib/api";

const { navSpy, mockAuth, hier } = vi.hoisted(() => ({
  navSpy: vi.fn(),
  mockAuth: { me: null as Me | null },
  hier: { orgs: vi.fn(), org: vi.fn(), apps: vi.fn(), app: vi.fn(), usersByApp: vi.fn(), createApp: vi.fn() },
}));
vi.mock("react-router-dom", async (orig) => ({
  ...(await orig<typeof import("react-router-dom")>()),
  useNavigate: () => navSpy,
  useParams: () => ({ orgId: "org-a", appId: "app-1" }),
}));
vi.mock("@/auth/AuthContext", () => ({ useAuth: () => ({ status: "authenticated", me: mockAuth.me }) }));
vi.mock("@/lib/hierarchy", () => ({ hierarchy: hier }));
vi.mock("@/lib/orgs", () => ({ orgs: { create: vi.fn() } }));

import OrganizationsRoster from "@/pages/admin/hierarchy/OrganizationsRoster";
import AppsList from "@/pages/admin/hierarchy/AppsList";
import UsersList from "@/pages/admin/hierarchy/UsersList";
import { PaginatedTable, type Column } from "@/components/hierarchy/PaginatedTable";
import { Breadcrumbs } from "@/components/hierarchy/Breadcrumbs";
import { ModelsSummary } from "@/components/hierarchy/cells";
import { KeyDetail } from "@/components/hierarchy/KeyDetail";
import type { Key } from "@/lib/keys";

const ADMIN = { accountId: "a", username: "op", role: "ADMIN", orgId: null, workspaces: [] } as unknown as Me;

function page(items: unknown[], extra: Record<string, unknown> = {}) {
  return { items, page: 0, size: 25, total_items: items.length, total_pages: 1, ...extra };
}
const ORG_ROWS = [
  { id: "org-a", name: "Acme", status: "ACTIVE", created_at: "2026-06-16T00:00:00Z",
    apps_count: 41, keys_count: 621, users_count: 533, max_budget: null, rpm_limit: null, tpm_limit: null, concurrency_limit: null, budget_window: null },
];

const APP_ROWS = [
  { id: "app-1", org_id: "org-a", name: "Billing", status: "ACTIVE", created_at: "2026-06-16T00:00:00Z",
    users_count: 24, keys_count: 88, max_budget: null, rpm_limit: null, tpm_limit: null, concurrency_limit: null, budget_window: null },
];
const USER_ROWS = [
  { id: "user-9", org_id: "org-a", app_id: "app-1", email: "dev@acme.com", status: "ACTIVE",
    created_at: "2026-06-16T00:00:00Z", keys_count: 7,
    max_budget: null, rpm_limit: null, tpm_limit: null, concurrency_limit: null, budget_window: null },
];

function renderPage(ui: React.ReactElement) {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(<QueryClientProvider client={qc}><MemoryRouter>{ui}</MemoryRouter></QueryClientProvider>);
}

beforeEach(() => {
  mockAuth.me = ADMIN;
  navSpy.mockReset();
  hier.orgs.mockResolvedValue(page(ORG_ROWS, { total_items: 43, total_pages: 5 }));
  hier.org.mockResolvedValue(ORG_ROWS[0]);
  hier.apps.mockResolvedValue(page(APP_ROWS));
  hier.app.mockResolvedValue(APP_ROWS[0]);
  hier.usersByApp.mockResolvedValue(page(USER_ROWS));
});
afterEach(() => vi.clearAllMocks());

describe("Organizations roster", () => {
  it("renders rows with batched counts and drills on row click (M-DRILL-NAV)", async () => {
    const user = userEvent.setup();
    renderPage(<OrganizationsRoster />);
    const row = await screen.findByText("Acme");
    // the batched counts render (never a per-row query)
    expect(screen.getByText("41")).toBeInTheDocument();   // apps
    expect(screen.getByText("621")).toBeInTheDocument();  // keys
    await user.click(row);
    expect(navSpy).toHaveBeenCalledWith("/admin-area/orgs/org-a/apps");
  });

  it("M-USERS-LIVE: the roster Users column is a live batched count (Slice 1b), not a placeholder", async () => {
    renderPage(<OrganizationsRoster />);
    const cell = (await screen.findByText("Acme")).closest("tr")!;
    // Slice 1b: the Users column shows the real count, and the 1a dimmed placeholder is gone
    expect(within(cell).getByText("533")).toBeInTheDocument();
    expect(within(cell).queryByTitle(/Users tier/i)).toBeNull();
  });
});

describe("PaginatedTable", () => {
  const cols: Column<{ id: string; name: string }>[] = [
    { key: "name", label: "Name", sortKey: "name", render: (r) => r.name },
    { key: "count", label: "Count", render: () => "x" },   // NOT sortable
  ];
  const data = { items: [{ id: "1", name: "one" }], page: 1, size: 25, total_items: 60, total_pages: 3 };

  function harness(onSearch = vi.fn(), onSort = vi.fn(), onPage = vi.fn()) {
    render(<MemoryRouter><PaginatedTable data={data} isLoading={false} columns={cols}
      rowKey={(r) => r.id} search="" onSearch={onSearch} searchPlaceholder="find..."
      sort="" onSort={onSort} page={1} onPage={onPage} noun="things" empty={<div>empty</div>} /></MemoryRouter>);
    return { onSearch, onSort, onPage };
  }

  it("M-SEARCH-RESET: typing search resets to page 0", async () => {
    const user = userEvent.setup();
    const { onSearch, onPage } = harness();
    await user.type(screen.getByPlaceholderText("find..."), "q");
    expect(onSearch).toHaveBeenCalled();
    expect(onPage).toHaveBeenCalledWith(0);
  });

  it("M-SORT-WIRE: a sortable header emits its wire key; a non-sortable header does not", async () => {
    const user = userEvent.setup();
    const { onSort } = harness();
    await user.click(screen.getByText("Name"));
    expect(onSort).toHaveBeenCalledWith("name");
    onSort.mockClear();
    await user.click(screen.getByText("Count"));   // no sortKey → inert
    expect(onSort).not.toHaveBeenCalled();
  });

  it("pager shows page N/M and steps", async () => {
    const user = userEvent.setup();
    const { onPage } = harness();
    expect(screen.getByText("page 2 / 3")).toBeInTheDocument();
    await user.click(screen.getByText("Next ->"));
    expect(onPage).toHaveBeenCalledWith(2);
  });
});

describe("Key models - bounded in the row, full in the detail (the 1000-model fix)", () => {
  const manyModels = Array.from({ length: 1000 }, (_, i) => `model-${i}`);
  const keyRow = {
    id: "k1", key_prefix: "sk-pointsman-abcd1234", label: "prod", status: "ACTIVE",
    allowed_models: manyModels, budget_usd: 500, rate_limit_rpm: 100, rate_limit_tpm: 20000,
    expires_at: null, created_at: "2026-06-01T00:00:00Z",
  } as unknown as Key;

  it("M-MODELS-BOUNDED: the row cell shows a COUNT, never the list (no unbounded cell)", () => {
    render(<MemoryRouter><ModelsSummary models={manyModels} /></MemoryRouter>);
    expect(screen.getByTestId("models-summary")).toHaveTextContent("1,000 models");
    // the row must NOT render individual model names — that's the whole point at scale
    expect(screen.queryByText("model-0")).toBeNull();
    expect(screen.queryByText("model-999")).toBeNull();
  });

  it("ModelsSummary: no allow-list -> 'no key-level limit' (the census's picker finding: the row must not claim the runtime)", () => {
    render(<MemoryRouter><ModelsSummary models={null} /></MemoryRouter>);
    expect(screen.getByText("no key-level limit")).toBeInTheDocument();
    expect(screen.queryByTestId("models-summary")).toBeNull();
  });

  it("the detail panel expands the full list - count + a searchable/scrollable area with the models", () => {
    render(<KeyDetail keyRow={keyRow} onClose={vi.fn()} onTest={vi.fn()} onRotate={vi.fn()} onRevoke={vi.fn()} rotating={false} />);
    expect(screen.getByTestId("models-count")).toHaveTextContent("1,000 models");
    // a filter appears past the threshold, and the scroll area actually contains the models
    expect(screen.getByLabelText("Filter models")).toBeInTheDocument();
    const list = screen.getByTestId("models-list");
    expect(within(list).getByText("model-0")).toBeInTheDocument();
    expect(within(list).getByText("model-999")).toBeInTheDocument();
  });

  it("detail with no allow-list explains 'any enabled model'", () => {
    render(<KeyDetail keyRow={{ ...keyRow, allowed_models: null }} onClose={vi.fn()} onTest={vi.fn()} onRotate={vi.fn()} onRevoke={vi.fn()} rotating={false} />);
    expect(screen.getByText(/any enabled model/i)).toBeInTheDocument();
    expect(screen.queryByTestId("models-list")).toBeNull();
  });
});

describe("Apps list (Slice 1b - the primary drill lands on Users, not Keys)", () => {
  it("M-APP-DRILL-USERS: a row drills to the app's Users, and the live Users count shows", async () => {
    const user = userEvent.setup();
    renderPage(<AppsList />);
    const row = await screen.findByText("Billing");
    expect(screen.getByText("24")).toBeInTheDocument();   // live users_count (was a placeholder in 1a)
    expect(screen.getByText("88")).toBeInTheDocument();   // keys_count
    await user.click(row);
    // the spine goes org → app → USERS (not straight to keys, which is now a secondary affordance)
    expect(navSpy).toHaveBeenCalledWith("/admin-area/orgs/org-a/apps/app-1/users");
  });
});

describe("Users list (Slice 1b - the tier between Apps and Keys)", () => {
  it("M-USER-DRILL-KEYS: a row renders email + batched keys count and drills to that user's keys", async () => {
    const user = userEvent.setup();
    renderPage(<UsersList />);
    const row = await screen.findByText("dev@acme.com");
    expect(screen.getByText("7")).toBeInTheDocument();    // batched keys_count, never a per-row query
    await user.click(row);
    expect(navSpy).toHaveBeenCalledWith("/admin-area/orgs/org-a/apps/app-1/users/user-9/keys");
  });

  it("M-STANDALONE-AFFORDANCE: the app's user-less keys stay reachable via a labelled secondary link", async () => {
    renderPage(<UsersList />);
    await screen.findByText("dev@acme.com");
    const link = screen.getByRole("link", { name: /standalone keys/i });
    expect(link).toHaveAttribute("href", "/admin-area/orgs/org-a/apps/app-1/keys");
  });
});

describe("Breadcrumbs", () => {
  it("M-ROOT-LOCK: a scoped root shows the [your root] lock; an unlocked root does not", () => {
    const { rerender } = render(<MemoryRouter><Breadcrumbs crumbs={[{ label: "Acme", to: "/x", locked: true }, { label: "Apps" }]} /></MemoryRouter>);
    expect(screen.getByTestId("root-lock")).toBeInTheDocument();
    rerender(<MemoryRouter><Breadcrumbs crumbs={[{ label: "Organizations", to: "/x" }, { label: "Apps" }]} /></MemoryRouter>);
    expect(screen.queryByTestId("root-lock")).toBeNull();
  });
});
