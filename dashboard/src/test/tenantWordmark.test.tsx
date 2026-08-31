import { describe, expect, it, vi, beforeEach } from "vitest";
import { render, screen } from "@testing-library/react";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import type { Me } from "@/lib/api";

/**
 * Whose console the wordmark says this is.
 *
 * <p>A member of one organization sees that organization; whoever runs the platform sees the
 * product. Beyond the white-label reading, the operational one is the reason it is pinned: an
 * operator narrowing to a tenant and an admin who only ever has one look at otherwise identical
 * screens, and the wordmark is the cheapest answer to "whose numbers am I about to act on?".
 *
 * <p>The trap this guards is the ADMIN-with-an-orgId combination. {@code projectAccount} derives
 * NOTHING for it, so such an account exists and is cross-tenant, and reading a name off its orgId
 * would put one customer's brand on a console that spans all of them.
 */

const { mockAuth, orgMock } = vi.hoisted(() => ({
  mockAuth: { me: null as Me | null },
  orgMock: vi.fn(),
}));
vi.mock("@/auth/AuthContext", () => ({
  useAuth: () => ({ status: "authenticated", me: mockAuth.me, logout: vi.fn() }),
}));
vi.mock("@/lib/hierarchy", async (orig) => ({
  ...(await orig<typeof import("@/lib/hierarchy")>()),
  hierarchy: { org: orgMock },
}));

import AppShell from "@/shell/AppShell";

const me = (over: Partial<Me>): Me =>
  ({ accountId: "a", username: "u", role: "VIEWER", orgId: null, workspaces: [], ...over });

function renderShell() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}>
      <MemoryRouter initialEntries={["/observe/overview"]}>
        <Routes>
          <Route element={<AppShell />}>
            <Route path="/observe/overview" element={<div>page</div>} />
          </Route>
        </Routes>
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

beforeEach(() => {
  orgMock.mockReset();
  orgMock.mockResolvedValue({ id: "o1", name: "Northwind Analytics" });
});

describe("the wordmark names whose console this is", () => {
  it("shows a tenant their own organization", async () => {
    mockAuth.me = me({ role: "TENANT_ADMIN", orgId: "o1" });
    renderShell();
    expect(await screen.findByText("Northwind Analytics")).toBeInTheDocument();
    expect(screen.queryByText("Pointsman")).toBeNull();
  });

  it("shows the operator the product, because an ADMIN spans every organization", async () => {
    mockAuth.me = me({ role: "ADMIN", orgId: null });
    renderShell();
    expect(await screen.findByText("Pointsman")).toBeInTheDocument();
    expect(orgMock).not.toHaveBeenCalled();
  });

  it("still shows the product to an ADMIN that carries an orgId", async () => {
    // projectAccount derives nothing for this combination, so the account is cross-tenant anyway.
    // Branching on the id rather than the role would brand a whole-platform console with one
    // customer's name.
    mockAuth.me = me({ role: "ADMIN", orgId: "o1" });
    renderShell();
    expect(await screen.findByText("Pointsman")).toBeInTheDocument();
    expect(orgMock).not.toHaveBeenCalled();
  });

  it("falls back to the product name when the org cannot be read, rather than an empty corner", async () => {
    orgMock.mockRejectedValue(new Error("503"));
    mockAuth.me = me({ role: "VIEWER", orgId: "o1" });
    renderShell();
    expect(await screen.findByText("Pointsman")).toBeInTheDocument();
  });

  it("never flashes the product name before a tenant's own", async () => {
    // Showing "Pointsman" and then swapping it for a customer's name is a visible beat of the
    // wrong brand. A placeholder holds the space instead.
    orgMock.mockReturnValue(new Promise(() => {}));   // never resolves
    mockAuth.me = me({ role: "TENANT_ADMIN", orgId: "o1" });
    renderShell();
    expect(screen.queryByText("Pointsman")).toBeNull();
  });
});
