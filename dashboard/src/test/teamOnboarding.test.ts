import { describe, expect, it, vi, beforeEach } from "vitest";
import { applyTeam, asHandoverText, parseEmails, planTeam } from "@/lib/teamOnboarding";
import type { UserRow } from "@/lib/hierarchy";

/**
 * Adding a team's people in one pass.
 *
 * <p>The load-bearing test here is the KEY KIND one. {@code IdentityResolver} makes a PERSONAL
 * key's owner a fail-closed fourth parent - the owner is the issuing SESSION's account, and the
 * key goes inactive if that account is ever disabled or deleted. Issuing personal keys on
 * colleagues' behalf would therefore tie a whole team's access to whoever happened to run the
 * dialog, and kill all of it the day they leave. Nothing about the word "personal" warns you; only
 * reading the resolver does.
 */

const { createUser, createForUser } = vi.hoisted(() => ({
  createUser: vi.fn(), createForUser: vi.fn(),
}));
vi.mock("@/lib/hierarchy", async (orig) => ({
  ...(await orig<typeof import("@/lib/hierarchy")>()),
  hierarchy: { createUser },
}));
vi.mock("@/lib/keys", async (orig) => ({
  ...(await orig<typeof import("@/lib/keys")>()),
  keys: { createForUser },
}));

const user = (email: string | null): UserRow => ({ email } as UserRow);
const noop = () => {};

beforeEach(() => {
  createUser.mockReset();
  createForUser.mockReset();
  createUser.mockImplementation((_app: string, email: string) =>
    Promise.resolve({ id: `u-${email}`, email }));
  createForUser.mockImplementation((id: string) =>
    Promise.resolve({ id: `k-${id}`, key: `sk-live-${id}`, key_prefix: "sk-live" }));
});

describe("parsing what people actually paste", () => {
  it("takes one address per line", () => {
    expect(parseEmails("a@x.com\nb@x.com").map((d) => d.email)).toEqual(["a@x.com", "b@x.com"]);
  });

  it("takes a comma or semicolon separated run, which is what a spreadsheet column gives you", () => {
    expect(parseEmails("a@x.com, b@x.com; c@x.com")).toHaveLength(3);
  });

  it("unwraps the display-name form a mail client produces", () => {
    expect(parseEmails("Srinivas Reddy <srinivas@acme.com>")[0].email).toBe("srinivas@acme.com");
  });

  it("skips blanks and comment lines", () => {
    expect(parseEmails("# the new starters\n\na@x.com\n\n")).toHaveLength(1);
  });
});

describe("planning", () => {
  it("skips someone already on the team, case-insensitively", () => {
    const plan = planTeam(parseEmails("SRINIVAS@acme.com"), [user("srinivas@acme.com")]);
    expect(plan.rows[0].status).toBe("duplicate");
    expect(plan.rows[0].problem).toBe("already on this team");
    expect(plan.creates).toBe(0);
  });

  it("survives a teammate with no email at all", () => {
    // A hierarchy user's email is nullable - the service identities under an app have none, and
    // reading .trim() off one of those threw before this was handled.
    expect(() => planTeam(parseEmails("a@x.com"), [user(null)])).not.toThrow();
    expect(planTeam(parseEmails("a@x.com"), [user(null)]).creates).toBe(1);
  });

  it("catches the same address twice in one paste", () => {
    const plan = planTeam(parseEmails("a@x.com\na@x.com"), []);
    expect(plan.rows[0].status).toBe("create");
    expect(plan.rows[1].problem).toBe("listed twice in your paste");
  });

  it("rejects what is plainly not an address, without waiting for a round trip", () => {
    for (const bad of ["Srinivas Reddy", "srinivas@acme", "@acme.com", "srinivas"]) {
      expect(planTeam(parseEmails(bad), []).rows[0].status, bad).toBe("invalid");
    }
  });
});

describe("applying", () => {
  it("issues SERVICE keys, never personal ones", async () => {
    // The whole reason this test exists: a personal key would die with the issuing account.
    await applyTeam("app-1", planTeam(parseEmails("a@x.com"), []), { issueKeys: true }, noop);
    expect(createForUser).toHaveBeenCalledWith("u-a@x.com",
      expect.objectContaining({ kind: "service" }));
    expect(createForUser).not.toHaveBeenCalledWith(expect.anything(),
      expect.objectContaining({ kind: "personal" }));
  });

  it("adds people without keys when that was not asked for", async () => {
    const out = await applyTeam("app-1", planTeam(parseEmails("a@x.com"), []),
      { issueKeys: false }, noop);
    expect(createForUser).not.toHaveBeenCalled();
    expect(out[0].ok).toBe(true);
    expect(out[0].issued).toBeUndefined();
  });

  it("keeps going after one person fails, and reports every row", async () => {
    // Not atomic: there is no bulk endpoint. The rows before a failure really are created.
    createUser.mockImplementation((_a: string, email: string) =>
      email === "bad@x.com" ? Promise.reject(new Error("nope"))
        : Promise.resolve({ id: `u-${email}`, email }));

    const out = await applyTeam("app-1",
      planTeam(parseEmails("a@x.com\nbad@x.com\nc@x.com"), []), { issueKeys: false }, noop);

    expect(out.map((r) => r.ok)).toEqual([true, false, true]);
    expect(out[1].error).toBe("nope");
  });

  it("calls a created-but-keyless row PARTIAL, because re-running would collide", async () => {
    createForUser.mockRejectedValue(new Error("rate limited"));
    const out = await applyTeam("app-1", planTeam(parseEmails("a@x.com"), []),
      { issueKeys: true }, noop);
    expect(out[0]).toMatchObject({ ok: true, partial: true, error: "rate limited" });
  });

  it("reports progress after each person, so the list fills in rather than spinning", async () => {
    const seen: number[] = [];
    await applyTeam("app-1", planTeam(parseEmails("a@x.com\nb@x.com\nc@x.com"), []),
      { issueKeys: false }, (r) => seen.push(r.length));
    expect(seen).toEqual([1, 2, 3]);
  });
});

describe("handover", () => {
  it("pairs each address with its key, and omits anyone who did not get one", async () => {
    createForUser.mockImplementation((id: string) =>
      id === "u-b@x.com" ? Promise.reject(new Error("no"))
        : Promise.resolve({ id: "k", key: `sk-${id}`, key_prefix: "sk" }));

    const out = await applyTeam("app-1", planTeam(parseEmails("a@x.com\nb@x.com"), []),
      { issueKeys: true }, noop);
    expect(asHandoverText(out)).toBe("a@x.com\tsk-u-a@x.com");
  });
});
