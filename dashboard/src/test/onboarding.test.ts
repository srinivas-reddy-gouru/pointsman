import { describe, expect, it } from "vitest";
import {
  derivesNothingReason, exampleRoster, generatePassword, outcomeSentence, parseRoster,
  planOnboarding, type DraftPerson,
} from "@/lib/onboarding";
import type { Account } from "@/lib/accounts";

/**
 * The onboarding planner.
 *
 * <p>The rules here are transcribed from {@code CoreProjector.projectAccount}, which derives a
 * grant for exactly three account shapes and SILENTLY skips every other one. That silence is the
 * thing the planner exists to predict: an admin attached to a single organisation produces a
 * principal with no grant, so the person can sign in and see nothing, and nothing anywhere tells
 * whoever onboarded them. Most of these tests are about that prediction being right.
 */

const DEFAULTS = { role: "VIEWER" as const, orgId: "", scopeId: "", scopeRole: "VIEWER" as const };
const ORGS = [{ id: "org-1", name: "Acme Corp" }, { id: "org-2", name: "Globex" }];
const noScopes = () => null;

const person = (over: Partial<DraftPerson> = {}): DraftPerson => ({
  key: "k", username: "srinivas", role: "VIEWER", orgId: "org-1", scopeId: "", scopeRole: "VIEWER",
  ...over,
});

describe("it predicts what the account's own role will derive", () => {
  it("knows the three shapes that produce access", () => {
    // projectAccount: ADMIN + no org -> OWNER at root; TENANT_ADMIN + org -> ADMIN there;
    // VIEWER + org -> VIEWER there.
    const rows = planOnboarding([
      person({ key: "a", username: "a", role: "ADMIN", orgId: "" }),
      person({ key: "b", username: "b", role: "TENANT_ADMIN", orgId: "org-1" }),
      person({ key: "c", username: "c", role: "VIEWER", orgId: "org-1" }),
    ], [], noScopes).rows;

    expect(rows.map((r) => r.derived)).toEqual([
      "owner of the whole platform",
      "admin of their organisation",
      "viewer of their organisation",
    ]);
    expect(rows.every((r) => !r.derivesNothing)).toBe(true);
  });

  it("flags an admin attached to one organisation, which derives NOTHING", () => {
    // The trap. projectAccount skips this shape, so the account exists with no grant at all.
    const row = planOnboarding([person({ role: "ADMIN", orgId: "org-1" })], [], noScopes).rows[0];
    expect(row.derived).toBeNull();
    expect(row.derivesNothing).toBe(true);
    expect(derivesNothingReason("ADMIN", true)).toMatch(/sign in and see nothing/i);
  });

  it("flags a scoped role with no organisation, which also derives nothing", () => {
    for (const role of ["TENANT_ADMIN", "VIEWER"] as const) {
      const row = planOnboarding([person({ role, orgId: "" })], [], noScopes).rows[0];
      expect(row.derivesNothing, role).toBe(true);
      expect(derivesNothingReason(role, false)).toMatch(/nothing to be given access to/i);
    }
  });

  it("stops flagging once an explicit placement covers the gap", () => {
    const row = planOnboarding(
      [person({ role: "ADMIN", orgId: "org-1", scopeId: "sc-1", scopeRole: "ADMIN" })],
      [], () => "Platform team").rows[0];
    expect(row.derivesNothing).toBe(true);          // the derivation is still nothing...
    expect(row.explicit).toBe("admin of Platform team");   // ...but the row is not left empty
  });
});

describe("it refuses rows the server would refuse, before anything is created", () => {
  const existing: Account[] = [{ id: "1", username: "srinivas", role: "VIEWER", enabled: true }];

  it("catches a name that already exists, case-insensitively", () => {
    const row = planOnboarding([person({ username: "SRINIVAS" })], existing, noScopes).rows[0];
    expect(row.status).toBe("conflict");
    expect(row.problem).toMatch(/already exists/i);
  });

  it("catches the same name twice within one paste", () => {
    const plan = planOnboarding([
      person({ key: "a", username: "jo" }), person({ key: "b", username: "jo" }),
    ], [], noScopes);
    expect(plan.rows[0].status).toBe("create");
    expect(plan.rows[1].status).toBe("conflict");
    expect(plan.rows[1].problem).toMatch(/appears twice/i);
  });

  it("catches a username the account service would reject", () => {
    // Checked BEFORE the organisation, deliberately: a row with both problems should be told to
    // fix its name first, since that is what the server would refuse on.
    for (const bad of ["a", "has space", "no/slash", ""]) {
      expect(planOnboarding([person({ username: bad })], [], noScopes).rows[0].status, bad)
        .toBe("invalid");
    }
  });

  it("counts creatable rows apart from problem rows", () => {
    const plan = planOnboarding([
      person({ key: "a", username: "new-one" }),
      person({ key: "b", username: "srinivas" }),
    ], existing, noScopes);
    expect(plan.creates).toBe(1);
    expect(plan.problems).toBe(1);
  });
});

describe("parsing a pasted roster", () => {
  it("takes a bare name and applies the defaults", () => {
    const out = parseRoster("srinivas\njo", { ...DEFAULTS, role: "TENANT_ADMIN", orgId: "org-2" }, ORGS);
    expect(out).toHaveLength(2);
    expect(out[0]).toMatchObject({ username: "srinivas", role: "TENANT_ADMIN", orgId: "org-2" });
  });

  it("reads a per-row role and organisation, matching the org by NAME", () => {
    // Nobody pastes a UUID by hand, so the name is the addressable thing.
    const out = parseRoster("sam, TENANT_ADMIN, Acme Corp", DEFAULTS, ORGS);
    expect(out[0]).toMatchObject({ username: "sam", role: "TENANT_ADMIN", orgId: "org-1" });
  });

  it("is forgiving about case and separators in the role", () => {
    expect(parseRoster("a, tenant admin, Globex", DEFAULTS, ORGS)[0].role).toBe("TENANT_ADMIN");
    expect(parseRoster("b\tviewer\tGlobex", DEFAULTS, ORGS)[0].role).toBe("VIEWER");
  });

  it("marks an organisation nobody has, rather than silently using the default", () => {
    const out = parseRoster("dana, VIEWER, Nowhere Ltd", DEFAULTS, ORGS);
    expect(out[0].orgId).toBe("?Nowhere Ltd");
    const row = planOnboarding(out, [], noScopes).rows[0];
    expect(row.status).toBe("invalid");
    expect(row.problem).toMatch(/no organisation is called "Nowhere Ltd"/);
  });

  it("skips blank lines and comments", () => {
    expect(parseRoster("# a heading\n\nsrinivas\n\n", DEFAULTS, ORGS)).toHaveLength(1);
  });
});

describe("the generated password", () => {
  it("is long, random, and free of characters that are misread when typed by hand", () => {
    const a = generatePassword();
    const b = generatePassword();
    expect(a).toHaveLength(20);
    expect(a).not.toEqual(b);
    // No 0/O/1/l/I: these are read off a screen and retyped.
    expect(a).not.toMatch(/[0O1lI]/);
  });
});

describe("the compose step teaches by example, not by format description", () => {
  it("builds the example from the deployment's OWN organisations", () => {
    // A greyed placeholder vanishes on the first keystroke and cannot be told from real input.
    // This is loadable text, and it names organisations that actually exist here.
    const ex = exampleRoster(ORGS);
    expect(ex).toContain("srinivas");
    expect(ex).toContain("Acme Corp");
    expect(ex).toContain("Globex");
    // Every line it produces must survive its own parser and plan cleanly.
    const plan = planOnboarding(parseRoster(ex, DEFAULTS, ORGS), [], () => null);
    expect(plan.problems).toBe(0);
    expect(plan.creates).toBe(3);
  });

  it("still gives a usable example when no organisation exists yet", () => {
    const ex = exampleRoster([]);
    expect(planOnboarding(parseRoster(ex, DEFAULTS, []), [], () => null).problems).toBe(0);
  });
});

describe("the outcome sentence answers 'what happens if I press this'", () => {
  it("names the access a shape derives", () => {
    expect(outcomeSentence("ADMIN", null, null, "VIEWER"))
      .toMatch(/sign in as an owner of the whole platform/);
    expect(outcomeSentence("VIEWER", "Acme Corp", null, "VIEWER"))
      .toMatch(/sign in as a viewer of Acme Corp/);
  });

  it("says plainly when a shape derives nothing at all", () => {
    // The page used to show only a warning about the INPUT. This says what the person gets.
    expect(outcomeSentence("ADMIN", "Acme Corp", null, "VIEWER"))
      .toBe("will be able to sign in, but will not be able to see anything");
  });

  it("adds the explicit placement when one was chosen", () => {
    expect(outcomeSentence("ADMIN", "Acme Corp", "Platform team", "ADMIN"))
      .toMatch(/as admin of Platform team/);
  });
});
