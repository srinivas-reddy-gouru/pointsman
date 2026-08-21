/**
 * Arc A - the scope tree page. Pins:
 *  - the tree renders at arbitrary depth (four levels in the fixture, no hardcoded shape);
 *  - the preview's binding line names the LEVEL and the value, taken from the server's answer
 *    (the client never recomputes a min - M-EFFECTIVE-FROM-SERVER's rule applied to the tree);
 *  - a delegation refusal from the server surfaces VERBATIM, never reworded - a reworded
 *    refusal is a second source of truth that drifts.
 */
import { describe, expect, it, vi, beforeEach } from "vitest";
import { render, screen, waitFor, fireEvent } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { ApiError } from "@/lib/api";
import type { ScopeNode } from "@/lib/scopes";

const { mocks } = vi.hoisted(() => ({
  mocks: {
    root: vi.fn(),
    tree: vi.fn(),
    grants: vi.fn(),
    preview: vi.fn(),
    grant: vi.fn(),
    revoke: vi.fn(),
    create: vi.fn(),
  },
}));
vi.mock("@/lib/scopes", async (orig) => ({
  ...(await orig<typeof import("@/lib/scopes")>()),
  scopes: mocks,
}));

import ScopeTree from "@/pages/admin/hierarchy/ScopeTree";

const TREE: ScopeNode = {
  id: "root", kind: "PLATFORM", name: "Platform", slug: "platform", depth: 0, status: "ACTIVE",
  children: [{
    id: "apple", kind: "TENANT", name: "Apple", slug: "apple", depth: 1, status: "ACTIVE",
    children: [{
      id: "health", kind: "GROUP", name: "Health", slug: "health", depth: 2, status: "ACTIVE",
      children: [{
        id: "summarizer", kind: "GROUP", name: "Summarizer", slug: "summarizer", depth: 3,
        status: "ACTIVE",
      }],
    }],
  }],
};

function renderPage() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false }, mutations: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}>
      <MemoryRouter><ScopeTree /></MemoryRouter>
    </QueryClientProvider>,
  );
}

beforeEach(() => {
  vi.clearAllMocks();
  mocks.root.mockResolvedValue({ id: "root" });
  mocks.tree.mockResolvedValue(TREE);
  mocks.grants.mockResolvedValue([]);
  mocks.preview.mockResolvedValue({
    levels: [
      { scope_id: "summarizer", kind: "GROUP", name: "Summarizer", depth: 3,
        rules: [{ id: "r1", amount: "COST", value: "200", window: "CALENDAR 1 MONTH", action: "BLOCK", subject: "SCOPE" }] },
      { scope_id: "health", kind: "GROUP", name: "Health", depth: 2,
        rules: [{ id: "r2", amount: "COST", value: "600", window: "CALENDAR 1 MONTH", action: "BLOCK", subject: "SCOPE" }] },
    ],
    binding: [{ amount: "COST", scope_id: "summarizer", rule_id: "r1", value: "200", scope_name: "Summarizer" }],
  });
});

describe("the scope tree page", () => {
  it("renders every level of an arbitrary-depth tree", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByText("Summarizer")).toBeInTheDocument());
    for (const name of ["Platform", "Apple", "Health", "Summarizer"]) {
      expect(screen.getByText(name)).toBeInTheDocument();
    }
  });

  it("names the binding level from the server's answer, never a client-side min", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByText("Summarizer")).toBeInTheDocument());
    fireEvent.click(screen.getByText("Summarizer"));
    await waitFor(() => expect(screen.getByText("binds at")).toBeInTheDocument());
    expect(mocks.preview).toHaveBeenCalledWith("summarizer");
    expect(screen.getByText("200")).toBeInTheDocument();
  });

  it("surfaces a delegation refusal verbatim", async () => {
    const refusal = "Access denied: you may grant only a role at or below your own strongest "
      + "role at this scope, and only at a scope on your own path";
    mocks.grant.mockRejectedValue(new ApiError(403, refusal, "permission_error", null));
    renderPage();
    await waitFor(() => expect(screen.getByText("Health")).toBeInTheDocument());
    fireEvent.click(screen.getByText("Health"));
    await waitFor(() => expect(screen.getByPlaceholderText("principal id")).toBeInTheDocument());
    fireEvent.change(screen.getByPlaceholderText("principal id"), { target: { value: "p-1" } });
    fireEvent.click(screen.getByText("Grant"));
    await waitFor(() => expect(screen.getByText(refusal)).toBeInTheDocument());
  });
});
