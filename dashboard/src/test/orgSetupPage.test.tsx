import { describe, expect, it, vi, beforeEach } from "vitest";
import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";

/**
 * Admin > Set up an organization - the page over {@code lib/orgSetup}.
 *
 * <p>What is pinned here is the honesty, not the layout. This surface looks like the registry
 * import and behaves differently in the one way that matters: it is not atomic. A reader who
 * carries the registry import's "nothing was applied" model over to this page will do the wrong
 * thing after a partial failure, so the page has to say so BEFORE the button and report per node
 * after it.
 */

const { orgsMock, createApp, createUser, createForUser, createInApp, apiMock } = vi.hoisted(() => ({
  orgsMock: vi.fn(), createApp: vi.fn(), createUser: vi.fn(),
  createForUser: vi.fn(), createInApp: vi.fn(), apiMock: vi.fn(),
}));
vi.mock("@/lib/hierarchy", async (orig) => ({
  ...(await orig<typeof import("@/lib/hierarchy")>()),
  hierarchy: { orgs: orgsMock, createApp, createUser },
}));
vi.mock("@/lib/keys", async (orig) => ({
  ...(await orig<typeof import("@/lib/keys")>()),
  keys: { createForUser, createInApp },
}));
vi.mock("@/lib/api", async (orig) => ({
  ...(await orig<typeof import("@/lib/api")>()),
  api: apiMock,
}));

vi.mock("@/lib/identityLookup", () => ({ organizationNames: async () => (await orgsMock()).items }));

import OrgSetup from "@/pages/admin/OrgSetup";

function renderPage() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}>
      <MemoryRouter><OrgSetup /></MemoryRouter>
    </QueryClientProvider>,
  );
}

const setDoc = async (yaml: string) => {
  const box = screen.getByTestId("setup-doc");
  await userEvent.clear(box);
  await userEvent.paste(yaml);      // paste, not type - typing YAML fights the textarea's autoindent
};

beforeEach(() => {
  for (const m of [orgsMock, createApp, createUser, createForUser, createInApp, apiMock]) m.mockReset();
  orgsMock.mockResolvedValue({ items: [] });
  apiMock.mockImplementation((_p: string, init?: { body?: { name?: string } }) =>
    Promise.resolve({ id: `o-${init?.body?.name}`, name: init?.body?.name }));
  createApp.mockImplementation((_o: string, name: string) => Promise.resolve({ id: `a-${name}`, name }));
  createUser.mockImplementation((_a: string, email: string) => Promise.resolve({ id: `u-${email}`, email }));
  createForUser.mockResolvedValue({ id: "k1", key: "sk-live-aaa" });
  createInApp.mockResolvedValue({ id: "k2", key: "sk-live-bbb" });
});

describe("before anything runs", () => {
  it("says it is not all-or-nothing, which is the one way it differs from the registry import", async () => {
    renderPage();
    expect(await screen.findByText(/This is not all-or-nothing/i)).toBeInTheDocument();
    expect(screen.getByText(/leaves everything before it standing/i)).toBeInTheDocument();
    // and it must NOT borrow the atomic import's language
    expect(screen.queryByText(/nothing was applied/i)).toBeNull();
  });

  it("explains why keys are service keys where the choice is being made for you", async () => {
    renderPage();
    expect(await screen.findByText(/Keys are service keys/i)).toBeInTheDocument();
    expect(screen.getByText(/tie their access to whoever ran this import/i)).toBeInTheDocument();
  });

  it("starts from a document that actually parses, rather than an empty box", async () => {
    renderPage();
    await userEvent.click(await screen.findByTestId("setup-review"));
    expect(screen.queryByTestId("setup-parse-error")).toBeNull();
    expect(await screen.findByTestId("setup-counts")).toBeInTheDocument();
  });
});

describe("the plan", () => {
  it("shows the parse error and stays put rather than planning from half a document", async () => {
    renderPage();
    await screen.findByTestId("setup-doc");
    await setDoc("organizations:\n  - notaname: x");
    await userEvent.click(screen.getByTestId("setup-review"));
    expect(screen.getByTestId("setup-parse-error").textContent).toMatch(/needs a name/);
    expect(screen.queryByTestId("setup-counts")).toBeNull();
  });

  it("counts creates, reuses and unusable rows separately", async () => {
    orgsMock.mockResolvedValue({ items: [{ id: "o-real", name: "Acme" }] });
    renderPage();
    await screen.findByTestId("setup-doc");
    await setDoc(`organizations:
  - name: Acme
    apps:
      - name: one
        users: [{email: good@x.com}, {email: bad}]`);
    await userEvent.click(screen.getByTestId("setup-review"));
    const counts = (await screen.findByTestId("setup-counts")).textContent!;
    expect(counts).toMatch(/2 to create/);       // the app and the valid user
    expect(counts).toMatch(/1 already there/);   // Acme
    expect(counts).toMatch(/1 unusable/);        // "bad"
  });

  it("renders the tree in the order it will execute, so the review IS the run", async () => {
    renderPage();
    await userEvent.click(await screen.findByTestId("setup-review"));
    const rows = (await screen.findAllByTestId(/^plan-node-/)).map((n) => n.textContent);
    expect(rows[0]).toMatch(/Northwind Analytics.*organization/);
    expect(rows[1]).toMatch(/search.*app/);
    expect(rows[2]).toMatch(/srinivas@northwind\.example.*person/);
  });
});

describe("applying", () => {
  it("creates the tree and hands the keys over once, saying they cannot be retrieved", async () => {
    renderPage();
    await userEvent.click(await screen.findByTestId("setup-review"));
    await userEvent.click(await screen.findByTestId("setup-apply"));

    expect(await screen.findByTestId("setup-summary")).toHaveTextContent("9 created");
    expect(screen.getByText(/shown once and cannot be retrieved/i)).toBeInTheDocument();
    expect(screen.getByText(/sk-live-aaa/)).toBeInTheDocument();
  });

  it("reports a partial run honestly, and tells the operator a re-run is safe to try", async () => {
    createApp.mockImplementation((_o: string, name: string) =>
      name === "search" ? Promise.reject(new Error("name taken"))
        : Promise.resolve({ id: `a-${name}`, name }));
    renderPage();
    await userEvent.click(await screen.findByTestId("setup-review"));
    await userEvent.click(await screen.findByTestId("setup-apply"));

    const summary = await screen.findByTestId("setup-summary");
    expect(summary.textContent).toMatch(/failed/);
    expect(screen.getByText("name taken")).toBeInTheDocument();
    expect(screen.getByText(/already live/i)).toBeInTheDocument();
    expect(screen.getByText(/reused rather than duplicated/i)).toBeInTheDocument();
  });

  it("does not offer to create when the plan would create nothing", async () => {
    orgsMock.mockResolvedValue({ items: [{ id: "o-real", name: "Acme" }] });
    renderPage();
    await screen.findByTestId("setup-doc");
    await setDoc("organizations:\n  - name: Acme");
    await userEvent.click(screen.getByTestId("setup-review"));
    expect(await screen.findByTestId("setup-apply")).toBeDisabled();
  });

  it("warns when the org roster could not be read, because the plan cannot check names", async () => {
    orgsMock.mockRejectedValue(new Error("503"));
    renderPage();
    await userEvent.click(await screen.findByTestId("setup-review"));
    expect(await screen.findByTestId("setup-parse-error")).toHaveTextContent("503");
    expect(screen.queryByTestId("setup-apply")).toBeNull();
  });
});

describe("the reused path", () => {
  it("creates apps under an existing org without recreating the org", async () => {
    orgsMock.mockResolvedValue({ items: [{ id: "o-real", name: "Northwind Analytics" }] });
    renderPage();
    await userEvent.click(await screen.findByTestId("setup-review"));
    const first = (await screen.findAllByTestId(/^plan-node-/))[0];
    expect(within(first).getByText("already there")).toBeInTheDocument();

    await userEvent.click(await screen.findByTestId("setup-apply"));
    await screen.findByTestId("setup-summary");
    expect(apiMock).not.toHaveBeenCalledWith("/admin/organizations", expect.anything());
    expect(createApp).toHaveBeenCalledWith("o-real", "search");
  });
});
