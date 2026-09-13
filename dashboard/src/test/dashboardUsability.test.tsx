import { describe, expect, it, vi } from "vitest";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import AppShell from "@/shell/AppShell";
import { PaginatedTable } from "@/components/hierarchy/PaginatedTable";

vi.mock("@/auth/AuthContext", () => ({ useAuth: () => ({
  me: { accountId: "a", username: "admin", role: "ADMIN", orgId: null, workspaces: [] }, logout: vi.fn(),
}) }));

it("searches authorized navigation and marks only the deepest current page", async () => {
  render(<QueryClientProvider client={new QueryClient()}><MemoryRouter initialEntries={["/admin-area/scopes"]}>
    <Routes><Route element={<AppShell />}><Route path="/admin-area/scopes" element={<h1>Scopes</h1>} /></Route></Routes>
  </MemoryRouter></QueryClientProvider>);
  expect(screen.getByRole("link", { name: "Scope tree" })).toHaveAttribute("aria-current", "page");
  expect(screen.getByRole("link", { name: "Organizations" })).not.toHaveAttribute("aria-current");
  const user = userEvent.setup();
  await user.type(screen.getByRole("searchbox", { name: "Find a page" }), "budget");
  expect(screen.getByRole("link", { name: "Budget usage" })).toBeInTheDocument();
  expect(screen.queryByRole("link", { name: "Providers" })).not.toBeInTheDocument();
  await user.clear(screen.getByRole("searchbox", { name: "Find a page" }));
  await user.type(screen.getByRole("searchbox", { name: "Find a page" }), "nonexistent");
  expect(screen.getByRole("status")).toHaveTextContent("No pages match");
});

describe("shared data tables", () => {
  it("makes sorting and row details keyboard-operable without a fake search control", async () => {
    const onSort = vi.fn(); const onOpen = vi.fn(); const onPage = vi.fn();
    render(<PaginatedTable data={{ items: [{ id: "1", name: "Example" }], page: 0, size: 25, total_items: 1, total_pages: 1 }}
      isLoading={false} columns={[{ key: "name", label: "Name", sortKey: "name", render: (r) => r.name }]}
      rowKey={(r) => r.id} onRowClick={onOpen} search="" onSearch={vi.fn()} searchPlaceholder=""
      sort="" onSort={onSort} page={0} onPage={onPage} empty="No items" noun="items" />);
    expect(screen.queryByRole("textbox")).not.toBeInTheDocument();
    const user = userEvent.setup();
    screen.getByRole("button", { name: "Name" }).focus();
    await user.keyboard("{Enter}");
    expect(onSort).toHaveBeenCalledWith("name");
    expect(onPage).toHaveBeenCalledWith(0);
    screen.getByRole("button", { name: "View items 1" }).focus();
    await user.keyboard(" ");
    expect(onOpen).toHaveBeenCalledOnce();
    expect(onOpen).toHaveBeenCalledWith({ id: "1", name: "Example" });
  });
});

it("keeps the demo overview and ledger aligned with their client contracts", async () => {
  const fixtures = await import("../../mock/fixtures");
  const overview: import("@/lib/observe").Overview = fixtures.METRICS_OVERVIEW;
  const requests: import("@/lib/observe").RequestPage = fixtures.REQUESTS;
  expect(overview.available).toBe(true);
  for (const row of requests.items) {
    expect(Number.isFinite(Date.parse(row.created_at))).toBe(true);
    expect(typeof row.cache_hit).toBe("boolean");
  }
});

it.each([
  ["providers", () => import("@/pages/connect/Providers")],
  ["cache", () => import("@/pages/control/Cache")],
  ["routing", () => import("@/pages/control/Routing")],
] as const)("shows a recoverable %s failure instead of onboarding or an indefinite loader", async (name, load) => {
  const { default: Page } = await load();
  vi.stubGlobal("fetch", vi.fn(() => Promise.resolve(new Response("{}", { status: 503 }))));
  try {
    render(<QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <MemoryRouter><Page /></MemoryRouter>
    </QueryClientProvider>);
    expect(await screen.findByRole("alert")).toHaveTextContent(`Could not load ${name}`);
    expect(screen.getByRole("button", { name: "Try again" })).toBeInTheDocument();
    expect(screen.queryByText("No providers yet")).not.toBeInTheDocument();
  } finally { vi.unstubAllGlobals(); }
});
