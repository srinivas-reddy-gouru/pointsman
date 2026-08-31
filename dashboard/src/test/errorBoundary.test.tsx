/**
 * The error-boundary slice — closes the OBSERVED white-screen defect (one render crash unmounted
 * the whole app during the UI-honesty live check). Pins:
 *  · THE SEAM (load-bearing): a throwing page renders the named fallback and the shell/nav SURVIVES.
 *    Mutation: remove the boundary from AppShell → the throw unmounts the tree, nav gone → RED —
 *    the mutation IS the reproduction of the real defect, not a proxy.
 *  · NAVIGATION RECOVERS: the boundary rides AppShell's pathname key, so navigating away renders
 *    normally. Mutation: drop the key → the fallback persists across navigation → RED.
 *  · REDACT-BY-DEFAULT: a thrown message's content NEVER reaches the DOM — class name + ref only.
 *  · CHART EXCEPTION (Ruling U): a throwing chart fails IN-SLOT while captions/siblings render; the
 *    fallback is IMPOSSIBLE to confuse with the designed empty states (distinct copy + test id).
 *    Mutation: make the chart fallback speak empty-state copy → RED.
 */
import { describe, expect, it, vi, beforeEach, afterEach } from "vitest";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import type { Me } from "@/lib/api";
import { ChartBoundary } from "@/components/ErrorBoundary";

const { mockAuth } = vi.hoisted(() => ({ mockAuth: { me: null as Me | null } }));
vi.mock("@/auth/AuthContext", () => ({
  useAuth: () => ({ status: "authenticated", me: mockAuth.me, logout: vi.fn() }),
}));

import AppShell from "@/shell/AppShell";

const ADMIN: Me = { accountId: "a", username: "root", role: "ADMIN", orgId: null, workspaces: [] };

/** The reproduction of the observed defect: a component whose RENDER throws. */
function Bomb(): never {
  throw new Error("SENTINEL_SECRET_do_not_render_me");
}

function renderShellWith(initialPath: string) {
  // The shell resolves the tenant name for its wordmark, so it needs the provider App always
  // supplies. This helper predates that and rendered the shell bare.
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}>
    <MemoryRouter initialEntries={[initialPath]}>
      <Routes>
        <Route element={<AppShell />}>
          <Route path="/observe/requests" element={<Bomb />} />
          <Route path="/observe/analytics" element={<div>RECOVERED-PAGE-OK</div>} />
        </Route>
      </Routes>
    </MemoryRouter>
    </QueryClientProvider>,
  );
}

let consoleSpy: ReturnType<typeof vi.spyOn>;

beforeEach(() => {
  mockAuth.me = ADMIN;
  // React logs uncaught render errors loudly; keep the test output clean but ASSERTABLE.
  consoleSpy = vi.spyOn(console, "error").mockImplementation(() => {});
});
afterEach(() => consoleSpy.mockRestore());

// ── the page seam ──────────────────────────────────────────────────────────────────

describe("the page-seam boundary", () => {
  it("THE SEAM: a throwing page degrades to the named fallback and the shell/nav SURVIVES", () => {
    renderShellWith("/observe/requests");
    expect(screen.getByTestId("page-render-error")).toBeInTheDocument();
    expect(screen.getByText(/This page hit a render error/)).toBeInTheDocument();
    expect(screen.getByText("/observe/requests")).toBeInTheDocument();      // names WHAT failed
    // the load-bearing half: the shell is alive — nav sections and links still in the document
    expect(screen.getByRole("navigation", { name: "Primary" })).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Analytics" })).toBeInTheDocument();
  });

  it("REDACT-BY-DEFAULT: the thrown message never reaches the DOM - class name + ref only", () => {
    renderShellWith("/observe/requests");
    expect(screen.queryByText(/SENTINEL_SECRET/)).toBeNull();
    expect(screen.getByText(/Error \| ref [a-z0-9]+/)).toBeInTheDocument();
    // and it is NOT swallowed: the full error went to the console under the ref
    expect(consoleSpy).toHaveBeenCalled();
  });

  it("NAVIGATION RECOVERS: the pathname key resets the boundary - the nav IS the retry", async () => {
    renderShellWith("/observe/requests");
    expect(screen.getByTestId("page-render-error")).toBeInTheDocument();
    await userEvent.click(screen.getByRole("link", { name: "Analytics" }));
    expect(screen.getByText("RECOVERED-PAGE-OK")).toBeInTheDocument();
    expect(screen.queryByTestId("page-render-error")).toBeNull();
  });
});

// ── the ruled chart exception (Ruling U) ───────────────────────────────────────────

describe("the chart-slot boundary", () => {
  it("a throwing chart fails IN-SLOT while captions, disclosures, and siblings keep rendering", () => {
    render(
      <section>
        <div>share of traffic over time - the caption</div>
        <ChartBoundary height={170}><Bomb /></ChartBoundary>
        <div>25% sample | shares and counts are estimates</div>
        <div>a sibling chart placeholder that still renders</div>
      </section>,
    );
    expect(screen.getByTestId("chart-render-error")).toBeInTheDocument();
    expect(screen.getByText(/This chart couldn't be drawn - render error/)).toBeInTheDocument();
    expect(screen.getByText(/the caption/)).toBeInTheDocument();
    expect(screen.getByText(/shares and counts are estimates/)).toBeInTheDocument();
    expect(screen.getByText(/sibling chart placeholder/)).toBeInTheDocument();
  });

  it("RULING U's hard constraint: the crashed-chart fallback CANNOT read as an honest empty state", () => {
    render(<ChartBoundary height={150}><Bomb /></ChartBoundary>);
    const fallback = screen.getByTestId("chart-render-error");
    // distinct copy — a render error must never wear the empty states' words
    expect(fallback).toHaveTextContent(/couldn't be drawn/);
    expect(screen.queryByText(/Nothing to converge on yet/)).toBeNull();
    expect(screen.queryByText(/hasn't arrived yet/)).toBeNull();
    expect(screen.queryByText(/no bandit-routed/)).toBeNull();
    // and never the sentinel message content either
    expect(screen.queryByText(/SENTINEL_SECRET/)).toBeNull();
  });
});
