import { describe, expect, it, vi, beforeEach } from "vitest";
import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";

/**
 * The onboarding page end to end, against mocked clients.
 *
 * <p>The load-bearing assertions are the two honesty ones: that the plan predicts the silent
 * no-grant shape BEFORE anything is created, and that the page never borrows the registry import's
 * all-or-nothing language, because unlike that import this is N sequential calls with no
 * transaction behind them.
 */

const { mocks } = vi.hoisted(() => ({
  mocks: {
    accountsList: vi.fn(), orgsList: vi.fn(), scopeRoot: vi.fn(), scopeTree: vi.fn(), accountNames: vi.fn(), orgNames: vi.fn(),
    grant: vi.fn(), createAccount: vi.fn(),
  },
}));
vi.mock("@/lib/accounts", () => ({ accounts: { list: mocks.accountsList } }));
vi.mock("@/lib/orgs", async (orig) => ({
  ...(await orig<typeof import("@/lib/orgs")>()),
  orgs: { first: mocks.orgsList },
}));
vi.mock("@/lib/scopes", async (orig) => ({
  ...(await orig<typeof import("@/lib/scopes")>()),
  scopes: { root: mocks.scopeRoot, children: vi.fn().mockResolvedValue({ items: [], total: 0 }), path: vi.fn().mockResolvedValue([]), grant: mocks.grant },
}));
vi.mock("@/lib/onboarding", async (orig) => ({
  ...(await orig<typeof import("@/lib/onboarding")>()),
  onboarding: { createAccount: mocks.createAccount },
}));

vi.mock("@/lib/identityLookup", () => ({ accountNames: mocks.accountNames, organizationNames: mocks.orgNames }));

import OnboardPeople from "@/pages/admin/OnboardPeople";

beforeEach(() => {
  for (const m of Object.values(mocks)) m.mockReset();
  mocks.accountNames.mockResolvedValue([{ id: "1", username: "srinivas" }]);
  mocks.orgNames.mockResolvedValue([]);
  mocks.accountsList.mockResolvedValue([
    { id: "1", username: "srinivas", role: "VIEWER", enabled: true },
  ]);
  mocks.orgsList.mockResolvedValue([{ id: "org-1", name: "Acme Corp" }]);
  mocks.scopeRoot.mockResolvedValue({ id: "sc-root", name: "Platform" });
  mocks.scopeTree.mockResolvedValue({
    id: "sc-root", kind: "PLATFORM", name: "Platform", slug: "platform", depth: 0,
    status: "ACTIVE", children: [],
  });
  mocks.createAccount.mockResolvedValue({ id: "acc-new", username: "x", role: "VIEWER", enabled: true });
});

function renderPage() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(<QueryClientProvider client={qc}><OnboardPeople /></QueryClientProvider>);
}

const toReview = async (roster: string) => {
  renderPage();
  await screen.findByLabelText("People to onboard");
  await userEvent.type(screen.getByLabelText("People to onboard"), roster);
  await userEvent.click(screen.getByRole("button", { name: /check the plan/i }));
  await screen.findByText(/Nothing has been created yet/i);
};

describe("the plan is shown before anything is created", () => {
  it("says nothing has been created yet, and separates creatable rows from problems", async () => {
    await toReview("newcomer\nsrinivas");
    expect(screen.getByText(/Nothing has been created yet/i)).toBeInTheDocument();
    expect(screen.getByText(/1 to create, 1 that cannot be/i)).toBeInTheDocument();
    expect(within(screen.getByTestId("plan-row-srinivas")).getByText(/already exists/i))
      .toBeInTheDocument();
  });

  it("warns that this is NOT atomic, unlike the registry import", async () => {
    // The registry import is all-or-nothing server-side. This is N calls from the browser, and
    // borrowing that language would promise a rollback nothing can perform.
    await toReview("newcomer");
    expect(screen.getByTestId("onboard-not-atomic"))
      .toHaveTextContent(/created one at a time, and it cannot be undone as a batch/i);
  });

  it("predicts the silent no-grant shape per row, before it is created", async () => {
    // ADMIN with an organisation is skipped by projectAccount: the person can sign in and see
    // nothing, and today nothing anywhere tells whoever onboarded them.
    mocks.orgNames.mockResolvedValue([{id:"org-1",name:"Acme Corp"}]);
    await toReview("dana, ADMIN, Acme Corp");
    expect(within(screen.getByTestId("plan-row-dana")).getByText(/gets no access at all/i))
      .toBeInTheDocument();
  });
});

describe("applying", () => {
  it("creates each person and reveals a one-time password", async () => {
    await toReview("newcomer");
    await userEvent.click(await screen.findByRole("button", { name: /create 1 sign-in/i }));

    expect(mocks.createAccount).toHaveBeenCalledTimes(1);
    const [username, password, role] = mocks.createAccount.mock.calls[0];
    expect(username).toBe("newcomer");
    expect(password).toHaveLength(20);
    expect(role).toBe("VIEWER");

    expect(await screen.findByTestId("onboard-once"))
      .toHaveTextContent(/These passwords are shown once/i);
    expect(within(screen.getByTestId("result-newcomer")).getByText(password)).toBeInTheDocument();
  });

  it("reports a person whose account was created but whose placement failed as PARTIAL", async () => {
    // The account exists; re-running the row would collide on the username. Calling that a plain
    // failure would send an operator to do exactly the wrong thing.
    mocks.grant.mockRejectedValue(new Error("nope"));
    renderPage();
    await screen.findByLabelText("People to onboard");
    // The tree loads after the root, so the option does not exist on first paint.
    await userEvent.click(await screen.findByRole("button", { name: "Select Platform" }));
    await userEvent.type(screen.getByLabelText("People to onboard"), "newcomer");
    await userEvent.click(screen.getByRole("button", { name: /check the plan/i }));
    await userEvent.click(await screen.findByRole("button", { name: /create 1 sign-in/i }));

    expect(await screen.findByText("created, but not placed")).toBeInTheDocument();
  });
});
