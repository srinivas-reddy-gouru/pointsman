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
    policy: vi.fn(),
    policyCreate: vi.fn(),
    policyDelete: vi.fn(),
    policyPreview: vi.fn(),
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
  mocks.policy.mockResolvedValue([]);
  mocks.policyPreview.mockResolvedValue({
    key: "allowed_models",
    unrestricted: false,
    value: ["gpt-4o"],
    conflict_empty: false,
    levels: [
      { scope_id: "apple", name: "Apple", kind: "TENANT", subject_kind: "SCOPE",
        value: ["gpt-4o", "llama3"], removed: [], binding: false },
      { scope_id: "health", name: "Health", kind: "GROUP", subject_kind: "SCOPE",
        value: ["gpt-4o"], removed: ["llama3"], binding: true },
    ],
    enforced_on_request_path: false,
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

  it("renders the composed policy from the server and never recomputes it", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByText("Summarizer")).toBeInTheDocument());
    fireEvent.click(screen.getByText("Summarizer"));
    // The effective set is the SERVER's answer (value: [gpt-4o]) even though the levels'
    // sets would let a client-side recomputation reach the same place - the pin is that the
    // client renders what it was told, provenance included.
    await waitFor(() => expect(screen.getAllByText("gpt-4o").length).toBeGreaterThan(0));
    expect(mocks.policyPreview).toHaveBeenCalledWith("summarizer");
    expect(screen.getByText(/removed here: llama3/)).toBeInTheDocument();
    expect(screen.getByText("restricts")).toBeInTheDocument();
  });

  it("says plainly that the request path does not read the tree policy yet", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByText("Summarizer")).toBeInTheDocument());
    fireEvent.click(screen.getByText("Summarizer"));
    await waitFor(() => expect(
      screen.getByText(/Not yet enforced on live traffic/)).toBeInTheDocument());
    expect(screen.getByText(/four-level allow-list/)).toBeInTheDocument();
  });

  it("surfaces a policy refusal verbatim", async () => {
    const refusal = "entries [o3-pro] are excluded by the composed allowed_models policy "
      + "above this scope";
    mocks.policyCreate.mockRejectedValue(new ApiError(400, refusal, "invalid_request_error", null));
    renderPage();
    await waitFor(() => expect(screen.getByText("Health")).toBeInTheDocument());
    fireEvent.click(screen.getByText("Health"));
    await waitFor(() => expect(
      screen.getByPlaceholderText("models, comma separated")).toBeInTheDocument());
    fireEvent.change(screen.getByPlaceholderText("models, comma separated"),
      { target: { value: "o3-pro" } });
    fireEvent.click(screen.getByText("Set"));
    await waitFor(() => expect(screen.getByText(refusal)).toBeInTheDocument());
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
