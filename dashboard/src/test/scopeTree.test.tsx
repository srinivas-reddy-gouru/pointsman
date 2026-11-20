import { describe, expect, it, vi, beforeEach } from "vitest";
import { render, screen, within, waitFor, act } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { readFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

/**
 * The scope tree, after a rewrite that fixed two separate failures.
 *
 * <p>The first was not a design problem: the page used six colour classes with no matching token
 * in index.css, so in Tailwind v4 - where an unknown utility emits nothing at all - every card lost
 * its border, every badge its fill, and `bg-ink text-paper` rendered near-black text on a near-black
 * button, making the primary actions invisible. That class of bug is invisible to a DOM test and to
 * a typechecker, which is why the first test here reads the stylesheet.
 *
 * <p>The second was vocabulary: the page rendered the wire's enums raw - REQUESTS, BLOCK,
 * ROLLING 1 MINUTE - to a reader who has never met the scope model.
 */

const SRC = resolve(dirname(fileURLToPath(import.meta.url)), "..");

const { mockScopes } = vi.hoisted(() => ({
  mockScopes: {
    grantPage:vi.fn(),policyPage:vi.fn(),policyEntry:vi.fn(),rulePage:vi.fn(),root: vi.fn(), tree: vi.fn(), children: vi.fn(), path: vi.fn(), grants: vi.fn(), grant: vi.fn(), revoke: vi.fn(),
    preview: vi.fn(), policy: vi.fn(), policyCreate: vi.fn(), policyDelete: vi.fn(),
    policyPreview: vi.fn(),
  },
}));
vi.mock("@/lib/scopes", async (orig) => ({
  ...(await orig<typeof import("@/lib/scopes")>()),
  scopes: mockScopes,
}));

import ScopeTree from "@/pages/admin/hierarchy/ScopeTree";

const TREE = {
  id: "sc-root", kind: "PLATFORM", name: "Platform", slug: "platform", depth: 0, status: "ACTIVE",
  children: [{
    id: "sc-acme", kind: "TENANT", name: "Acme Corp", slug: "acme", depth: 1, status: "ACTIVE",
    children: [{
      id: "sc-team", kind: "GROUP", name: "Platform team", slug: "platform-team",
      depth: 2, status: "ACTIVE", children: [],
    }],
  }],
};

beforeEach(() => {
  for (const fn of Object.values(mockScopes)) fn.mockReset();
  mockScopes.root.mockResolvedValue({ id: "sc-root", kind: "PLATFORM", name: "Platform" });
  mockScopes.tree.mockResolvedValue(TREE);
  mockScopes.children.mockImplementation(async id => { const node = id === "sc-root" ? TREE : id === "sc-acme" ? TREE.children[0] : TREE.children[0].children[0]; return { items: node.children, total: node.children.length }; });
  mockScopes.path.mockResolvedValue([TREE]);
  mockScopes.grants.mockResolvedValue([
    { id: "g-1", principal_id: "u-srinivas", scope_id: "sc-team", role: "ADMIN",
      expires_at: null, granted_by: "acc-1", created_at: "2026-08-01T00:00:00Z" },
  ]);
  // The wire's own vocabulary: LimitAmount / LimitAction / LimitWindow, verbatim.
  mockScopes.preview.mockResolvedValue({
    levels: [
      { scope_id: "sc-acme", kind: "TENANT", name: "Acme Corp", depth: 1, rules: [
        { id: "r-1", amount: "COST", value: "50", window: "CALENDAR 1 DAY",
          action: "BLOCK", subject: "SCOPE" }] },
      { scope_id: "sc-team", kind: "GROUP", name: "Platform team", depth: 2, rules: [
        { id: "r-2", amount: "TOKENS", value: "40000", window: "ROLLING 1 MINUTE",
          action: "THROTTLE", subject: "SCOPE" }] },
    ],
    binding: [{ amount: "COST", scope_id: "sc-acme", rule_id: "r-1", value: "50",
      scope_name: "Acme Corp" }],
  });
  mockScopes.policy.mockResolvedValue([]);
  mockScopes.grantPage.mockImplementation(async()=>({items:await mockScopes.grants(),total:1}));
  mockScopes.policyPage.mockResolvedValue({items:[],total:0});
  mockScopes.rulePage.mockImplementation(async()=>({items:(await mockScopes.preview()).levels.flatMap((l:{name:string;rules:unknown[]})=>l.rules.map((r:unknown)=>({...r as object,scope_name:l.name}))),total:2}));
  mockScopes.policyPreview.mockResolvedValue({
    key: "allowed_models", unrestricted: false, value: ["gpt-4o-mini"], conflict_empty: false,
    enforced_on_request_path: false,
    levels: [{ scope_id: "sc-team", name: "Platform team", kind: "GROUP", subject_kind: "SCOPE",
      value: ["gpt-4o-mini"], removed: ["gpt-4o"], binding: true }],
  });
});

function renderPage(qc = new QueryClient({ defaultOptions: { queries: { retry: false } } })) {
  return render(<QueryClientProvider client={qc}><ScopeTree /></QueryClientProvider>);
}

describe("the page uses colour tokens that actually exist", () => {
  it("references no Tailwind colour class this design system cannot produce", () => {
    // The original bug: bg-paper, bg-surface-sunken, bg-accent-soft, text-accent-strong,
    // text-paper and border-line are not tokens, so ~28 utilities emitted nothing. A typechecker
    // cannot see this and a DOM test cannot either - the class lands in the DOM either way.
    const css = readFileSync(join(SRC, "index.css"), "utf8");
    const tokens = new Set([...css.matchAll(/--color-([a-z0-9-]+):/g)].map((m) => m[1]));
    const source = readFileSync(join(SRC, "pages/admin/hierarchy/ScopeTree.tsx"), "utf8")
      .split("\n").filter((l) => !/^\s*(\*|\/\/)/.test(l)).join("\n");

    // Only the colour-taking utilities, and only the token part of each.
    const used = [...source.matchAll(/\b(?:bg|text|border|ring|fill|stroke)-([a-z][a-z0-9-]*)/g)]
      .map((m) => m[1])
      .filter((t) => !["left", "center", "right", "white", "black", "transparent", "current",
        "dashed", "solid", "none", "b", "l", "t", "r", "x", "y"].includes(t));

    const unknown = [...new Set(used)].filter((t) => !tokens.has(t));
    expect(unknown, `not colour tokens in index.css: ${unknown.join(", ")}`).toEqual([]);
  });
});

describe("it says what a scope is before using the word", () => {
  it("leads with a definition rather than with the tree", async () => {
    renderPage();
    expect(await screen.findByText(/A scope is one level of your organisation/i)).toBeInTheDocument();
    expect(screen.getByText(/Everything flows downwards/i)).toBeInTheDocument();
  });

  it("explains the fixed chain with the tree path off before a selection", async () => {
    renderPage();
    const warning = await screen.findByTestId("scope-path-mode");
    expect(warning).toHaveAttribute("role", "status");
    await waitFor(() => expect(warning).toHaveTextContent(/mirrored scopes still apply/i));
    expect(warning).toHaveTextContent(/additional deeper scope/i);
    expect(warning).toHaveTextContent(/Management permissions.*different/i);
    expect(warning).not.toHaveTextContent(/Nothing on this page is deciding/);
    expect(within(warning).getByRole("link", {name: "Fixed-chain guide"})).toHaveAttribute("href", expect.stringContaining("the-fixed-chain.md"));
    expect(within(warning).getByRole("link", {name: "Hierarchy guide"})).toBeVisible();
  });
  it("reports tree mode without claiming all displayed rows are enforced", async () => {
    mockScopes.policyPreview.mockResolvedValue({enforced_on_request_path: true});
    renderPage();
    await waitFor(() => expect(screen.getByTestId("scope-path-mode")).toHaveTextContent(/stored path/i));
    expect(screen.getByTestId("scope-path-mode")).toHaveTextContent(/not.*per-rule.*verdict/i);
  });
  it("marks invalidated retained mode evidence unverified", async () => {
    const qc = new QueryClient({defaultOptions: {queries: {retry: false}}});
    renderPage(qc);
    await waitFor(() => expect(screen.getByTestId("scope-path-mode")).toHaveTextContent(/tree path is off/));
    await act(() => qc.invalidateQueries({queryKey: ["scope-policy-preview"], refetchType: "none"}));
    await waitFor(() => expect(screen.getByTestId("scope-path-mode")).toHaveTextContent(/unverified/));
  });
  it.each(["missing", "loading", "error"])("keeps %s mode unknown", async state => {
    if (state === "loading") mockScopes.policyPreview.mockReturnValue(new Promise(() => {}));
    else if (state === "error") mockScopes.policyPreview.mockRejectedValue(new Error("offline"));
    else mockScopes.policyPreview.mockResolvedValue({});
    renderPage();
    expect(await screen.findByTestId("scope-path-mode")).toHaveTextContent(/unverified/i);
    expect(screen.getByTestId("scope-path-mode")).not.toHaveTextContent(/tree path is off/i);
  });
});

describe("the selected level explains itself", () => {
  const pick = async () => {
    renderPage();
    await userEvent.click(await screen.findByRole("button", { name: "Open Acme Corp" }));
    await userEvent.click(await screen.findByTestId("scope-row-platform-team"));
  };

  it("translates the limit enums into something readable", async () => {
    await pick();
    // COST/BLOCK/CALENDAR 1 DAY are exact and unreadable; these are the same facts in words.
    const levels = await screen.findAllByTestId("scope-path-levels");
    const limits = levels[0];
    expect(within(limits).getByText(/Spend/)).toBeInTheDocument();
    expect(within(limits).getByText(/refuses/)).toBeInTheDocument();
    expect(within(limits).getByText(/the request is turned away once this is reached/i)).toBeInTheDocument();
    expect(within(limits).getByText(/the request waits for room rather than failing/i)).toBeInTheDocument();
    // Money gets a $; a token count does not.
    expect(within(limits).getByText(/\$50/)).toBeInTheDocument();
    expect(within(limits).getByText(/40000/)).toBeInTheDocument();
  });

  it("names the level a limit is set at, and flags when it is above you", async () => {
    // "binds at" was the old wording. The useful fact is that the number stopping you is usually
    // NOT set where you are looking.
    await pick();
    const binding = await screen.findByTestId("scope-binding-COST");
    expect(within(binding).getByText(/Spend/)).toBeInTheDocument();
    expect(within(binding).getByText(/Acme Corp/)).toBeInTheDocument();
    expect(within(binding).getByText(/a level above this one/i)).toBeInTheDocument();
  });

  it("explains the delegation rule where a refusal would otherwise be baffling", async () => {
    await pick();
    expect(await screen.findByText(/You can only give away what you already hold/i))
      .toBeInTheDocument();
  });

  it("says what a role can do, not just its name", async () => {
    await pick();
    expect(await screen.findByText(/can configure it: limits, allowed models, keys/i))
      .toBeInTheDocument();
  });

  it("shows what a level dropped from the allowed-model list", async () => {
    await pick();
    expect(await screen.findByText(/dropped here:/i)).toBeInTheDocument();
    expect(screen.getByText("narrows it here")).toBeInTheDocument();
  });
});
