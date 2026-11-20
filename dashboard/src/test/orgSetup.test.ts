import { describe, expect, it, vi, beforeEach } from "vitest";
import {
  applySetup, asHandoverText, EXAMPLE_SETUP, parseSetup, planSetup, SetupParseError,
} from "@/lib/orgSetup";
import type { OrgRow } from "@/lib/hierarchy";

/**
 * Standing up an organization from one document.
 *
 * <p>The load-bearing tests here are the ones about what this is NOT. The registry import next door
 * plans and applies inside a server transaction, so its failure story is "nothing was applied".
 * This has no bulk endpoint behind it: it is N sequential browser calls, and the tests pin that a
 * failure leaves earlier nodes standing, that a failed parent skips its subtree rather than
 * orphaning it, and that a re-run reuses rather than duplicates.
 *
 * <p>And the KEY KIND test, for the same reason {@code teamOnboarding} carries one: a personal
 * key's owner is the issuing SESSION's account and a fail-closed fourth parent, so personal keys
 * minted here would tie a whole customer's access to whoever ran the import.
 */

const { createApp, createUser, createForUser, createInApp, apiMock } = vi.hoisted(() => ({
  createApp: vi.fn(), createUser: vi.fn(), createForUser: vi.fn(), createInApp: vi.fn(),
  apiMock: vi.fn(),
}));
vi.mock("@/lib/hierarchy", async (orig) => ({
  ...(await orig<typeof import("@/lib/hierarchy")>()),
  hierarchy: { createApp, createUser },
}));
vi.mock("@/lib/keys", async (orig) => ({
  ...(await orig<typeof import("@/lib/keys")>()),
  keys: { createForUser, createInApp },
}));
vi.mock("@/lib/api", async (orig) => ({
  ...(await orig<typeof import("@/lib/api")>()),
  api: apiMock,
}));

const org = (name: string, id = `o-${name}`): OrgRow => ({ id, name } as OrgRow);
const noop = () => {};

beforeEach(() => {
  for (const m of [createApp, createUser, createForUser, createInApp, apiMock]) m.mockReset();
  apiMock.mockImplementation((path: string, init?: { body?: { name?: string } }) =>
    path === "/admin/organizations"
      ? Promise.resolve({ id: `o-${init?.body?.name}`, name: init?.body?.name })
      : Promise.reject(new Error(`unexpected ${path}`)));
  createApp.mockImplementation((orgId: string, name: string) =>
    Promise.resolve({ id: `a-${name}`, org_id: orgId, name }));
  createUser.mockImplementation((appId: string, email: string) =>
    Promise.resolve({ id: `u-${email}`, email, app_id: appId }));
  const key = (id: string) => Promise.resolve({ id: `k-${id}`, key: `sk-live-${id}` });
  createForUser.mockImplementation((id: string) => key(id));
  createInApp.mockImplementation((id: string) => key(id));
});

describe("parsing", () => {
  it("takes YAML and JSON alike, because YAML is a superset and operators have both", () => {
    expect(parseSetup("organizations:\n  - name: Acme\n").organizations[0].name).toBe("Acme");
    expect(parseSetup('{"organizations":[{"name":"Acme"}]}').organizations[0].name).toBe("Acme");
  });

  it("refuses a malformed document rather than planning from half of it", () => {
    // An operator with a broken file needs the parse error, not a plan built from the readable part.
    expect(() => parseSetup("organizations:\n  - name: [unclosed")).toThrow(SetupParseError);
    expect(() => parseSetup("")).toThrow(/empty/);
    expect(() => parseSetup("apps:\n  - name: x")).toThrow(/organizations/);
  });

  it("names the path of a deep mistake, so it can be found", () => {
    expect(() => parseSetup("organizations:\n  - name: Acme\n    apps:\n      - users: []"))
      .toThrow(/organizations\[0\]\.apps\[0\]/);
  });

  it("parses its own example, which is the page's starting point", () => {
    const doc = parseSetup(EXAMPLE_SETUP);
    expect(doc.organizations[0].apps).toHaveLength(2);
  });
});

describe("planning", () => {
  const doc = () => parseSetup(EXAMPLE_SETUP);

  it("flattens to exactly the list the applier will walk, in order", () => {
    // What you review is literally what runs - the plan is not a summary of a nested walk.
    const kinds = planSetup(doc(), []).nodes.map((n) => n.kind);
    expect(kinds).toEqual([
      "org", "app", "user", "user-key", "user", "app-key", "app", "user", "user-key",
    ]);
  });

  it("reuses an organization that already exists rather than duplicating it", () => {
    const plan = planSetup(doc(), [org("Northwind Analytics")]);
    expect(plan.nodes[0].status).toBe("exists");
    expect(plan.nodes[0].existingId).toBe("o-Northwind Analytics");
    expect(plan.nodes[1].status).toBe("create");   // its apps are still created under it
  });

  it("matches an existing organization case-insensitively, since the document has no ids", () => {
    expect(planSetup(doc(), [org("NORTHWIND ANALYTICS")]).nodes[0].status).toBe("exists");
  });

  it("catches the same organization or app listed twice in one document", () => {
    const d = parseSetup(`organizations:
  - name: Acme
    apps: [{name: one}, {name: one}]
  - name: acme`);
    expect(d.organizations).toHaveLength(2);
    const plan = planSetup(d, []);
    expect(plan.nodes.find((n) => n.kind === "org" && n.problem)?.problem)
      .toBe("listed twice in this document");
    expect(plan.nodes.filter((n) => n.status === "invalid")).toHaveLength(2);
  });

  it("rejects what is plainly not an address without waiting for a round trip", () => {
    const plan = planSetup(parseSetup(`organizations:
  - name: Acme
    apps:
      - name: one
        users: [{email: "not-an-address"}]`), []);
    const user = plan.nodes.find((n) => n.kind === "user")!;
    expect(user.status).toBe("invalid");
    expect(user.problem).toBe("not a usable email address");
  });

  it("plans no key for a user it already rejected", () => {
    const plan = planSetup(parseSetup(`organizations:
  - name: Acme
    apps:
      - name: one
        users: [{email: nope, key: true}]`), []);
    expect(plan.nodes.filter((n) => n.kind === "user-key")).toHaveLength(0);
  });

  it("carries the org cap onto the node, so it is created with it rather than after", () => {
    expect(planSetup(doc(), []).nodes[0].maxBudget).toBe(5000);
  });
});

describe("applying", () => {
  it("issues SERVICE keys, never personal ones", async () => {
    // A personal key's owner is the issuing session's account and a fail-closed fourth parent, so
    // one minted here would die with whoever ran the import - taking the customer's access with it.
    await applySetup(planSetup(parseSetup(EXAMPLE_SETUP), []), noop);
    for (const m of [createForUser, createInApp]) {
      expect(m).toHaveBeenCalledWith(expect.anything(), expect.objectContaining({ kind: "service" }));
      expect(m).not.toHaveBeenCalledWith(expect.anything(),
        expect.objectContaining({ kind: "personal" }));
    }
  });

  it("hangs each child off the id its parent actually got back", async () => {
    await applySetup(planSetup(parseSetup(EXAMPLE_SETUP), []), noop);
    expect(createApp).toHaveBeenCalledWith("o-Northwind Analytics", "search");
    expect(createUser).toHaveBeenCalledWith("a-search", "srinivas@northwind.example");
    expect(createForUser).toHaveBeenCalledWith("u-srinivas@northwind.example", expect.anything());
  });

  it("creates apps under an EXISTING org using the id the plan found", async () => {
    await applySetup(planSetup(parseSetup(EXAMPLE_SETUP), [org("Northwind Analytics", "o-real")]), noop);
    expect(apiMock).not.toHaveBeenCalledWith("/admin/organizations", expect.anything());
    expect(createApp).toHaveBeenCalledWith("o-real", "search");
  });

  it("skips a whole subtree when its parent could not be created, rather than orphaning it", async () => {
    // Trying anyway would bury the one error that matters under a run of identical 404s.
    createApp.mockImplementation((_o: string, name: string) =>
      name === "search" ? Promise.reject(new Error("name taken"))
        : Promise.resolve({ id: `a-${name}`, name }));

    const out = await applySetup(planSetup(parseSetup(EXAMPLE_SETUP), []), noop);
    const failed = out.find((r) => r.node.kind === "app" && r.node.name === "search")!;
    expect(failed.error).toBe("name taken");
    const orphans = out.filter((r) => r.node.name.includes("northwind") && r.skipped);
    expect(orphans.length).toBeGreaterThan(0);
    expect(orphans[0].error).toMatch(/parent was not created/);
    expect(createUser).not.toHaveBeenCalledWith("a-search", expect.anything());
  });

  it("keeps going after a failure - this is NOT a transaction and must not read as one", async () => {
    createApp.mockImplementation((_o: string, name: string) =>
      name === "search" ? Promise.reject(new Error("nope"))
        : Promise.resolve({ id: `a-${name}`, name }));
    const out = await applySetup(planSetup(parseSetup(EXAMPLE_SETUP), []), noop);
    expect(out.find((r) => r.node.name === "billing")!.ok).toBe(true);
  });

  it("reports after every node, so a long import shows where it stopped", async () => {
    const seen: number[] = [];
    await applySetup(planSetup(parseSetup(EXAMPLE_SETUP), []), (d) => seen.push(d.length));
    expect(seen).toEqual([1, 2, 3, 4, 5, 6, 7, 8, 9]);
  });

  it("passes a key's own settings through, and omits what was not set", async () => {
    await applySetup(planSetup(parseSetup(EXAMPLE_SETUP), []), noop);
    expect(createInApp).toHaveBeenCalledWith("a-search",
      { kind: "service", label: "search-ci", rate_limit_rpm: 600 });
    expect(createForUser).toHaveBeenCalledWith("u-ops@northwind.example",
      { kind: "service", label: "billing-ops", budget_usd: 250 });
  });
});

describe("handover", () => {
  it("pairs every issued key with who it belongs to, and lists nothing else", async () => {
    const out = await applySetup(planSetup(parseSetup(EXAMPLE_SETUP), []), noop);
    const lines = asHandoverText(out).split("\n");
    expect(lines).toHaveLength(3);   // two user keys and one app key
    expect(lines[0]).toBe("key for srinivas@northwind.example\tsk-live-u-srinivas@northwind.example");
  });
});
