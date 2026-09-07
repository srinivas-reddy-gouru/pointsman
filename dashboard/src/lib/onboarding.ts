import { api } from "@/lib/api";
import type { Account } from "@/lib/accounts";
import type { GrantRole, ScopeNode } from "@/lib/scopes";

/**
 * Onboarding people: parsing a pasted roster, planning what each row will do, and applying the
 * plan one person at a time.
 *
 * <h2>What the backend actually supports, and what it does not</h2>
 *
 * <p><b>A person is an admin account.</b> {@code POST /admin/users} creates one, and
 * {@code CoreProjector.projectAccount} mirrors it into a PRINCIPAL with the same id. That
 * projection is the only way a principal comes into existence - nothing calls
 * {@code CoreStore.createPrincipal} over HTTP - so an admin account is the only identity a scope
 * grant can attach to. The email-only hierarchy users under an app are a separate space and the
 * projector deliberately keeps them out of it ("keeps users out of the principals id space until
 * the users projection lands"), so they cannot be granted anything today.
 *
 * <p><b>The account's role derives a grant, but only for three shapes.</b> Reading
 * {@code projectAccount}: ADMIN with no org becomes OWNER at the root; TENANT_ADMIN with an org
 * becomes ADMIN at that org's tenant scope; VIEWER with an org becomes VIEWER there. Every other
 * combination - notably ADMIN *with* an org - is skipped, leaving a principal with no grant at
 * all. That silence is the single most confusing thing about onboarding here, so the planner
 * predicts it per row and says so before anything is created.
 *
 * <p><b>There is no bulk endpoint, and therefore no atomicity.</b> The registry import is
 * all-or-nothing because the server plans and applies it in one transaction. This has no server
 * counterpart: it is N sequential calls from the browser, so a failure at row 7 leaves rows 1-6
 * created. The UI must never borrow the registry import's "nothing applied" language.
 *
 * <p><b>There is no invite flow.</b> No temp password, no reset token, no force-change flag exists
 * in the gateway. {@code createUser} takes a raw password and encodes it. So onboarding has to
 * mint a password per person and show it once - and be honest that nothing forces a change later.
 */

export type AccountRole = "ADMIN" | "TENANT_ADMIN" | "VIEWER";

export const ACCOUNT_ROLES: AccountRole[] = ["ADMIN", "TENANT_ADMIN", "VIEWER"];

/** One person as typed or pasted, before planning. */
export interface DraftPerson {
  /** Stable across edits so React keys and results can be matched back to rows. */
  key: string;
  username: string;
  role: AccountRole;
  /** Legacy organisation id, or "" for none. Drives the derived grant. */
  orgId: string;
  /** Scope to place them at explicitly, or "" to add no grant of our own. */
  scopeId: string;
  scopeRole: GrantRole;
}

export type RowStatus = "create" | "conflict" | "invalid";

export interface PlanRow {
  key: string;
  person: DraftPerson;
  status: RowStatus;
  /** Why this row cannot be applied, when status is not "create". */
  problem?: string;
  /** What the account's own role will derive, in words. Null when nothing is derived. */
  derived: string | null;
  /** True when the role/org combination derives NOTHING - the silent case. */
  derivesNothing: boolean;
  /** The explicit grant this row will add, in words. Null when none was chosen. */
  explicit: string | null;
}

export interface Plan {
  rows: PlanRow[];
  creates: number;
  problems: number;
}

const USERNAME_OK = /^[A-Za-z0-9._-]{2,64}$/;

/**
 * Parses a pasted roster. One person per line:
 *
 * <pre>username, role, organisation</pre>
 *
 * Role and organisation are optional and fall back to the form's defaults. Organisation is matched
 * on NAME, case-insensitively, because nobody pastes a UUID by hand.
 */
export function parseRoster(
  text: string,
  defaults: { role: AccountRole; orgId: string; scopeId: string; scopeRole: GrantRole },
  orgs: { id: string; name: string }[],
): DraftPerson[] {
  const byName = new Map(orgs.map((o) => [o.name.trim().toLowerCase(), o.id]));
  const out: DraftPerson[] = [];
  const lines = text.split("\n").map((l) => l.trim()).filter(Boolean);

  for (const [i, line] of lines.entries()) {
    if (line.startsWith("#")) continue;
    const parts = line.split(/[,\t]/).map((p) => p.trim());
    const username = parts[0] ?? "";
    if (!username) continue;

    const roleRaw = (parts[1] ?? "").toUpperCase().replace(/[\s-]/g, "_");
    const role = (ACCOUNT_ROLES as string[]).includes(roleRaw)
      ? (roleRaw as AccountRole) : defaults.role;

    const orgRaw = (parts[2] ?? "").trim();
    const orgId = orgRaw ? (byName.get(orgRaw.toLowerCase()) ?? "?" + orgRaw) : defaults.orgId;

    out.push({
      key: `r${i}-${username}`,
      username, role, orgId,
      scopeId: defaults.scopeId,
      scopeRole: defaults.scopeRole,
    });
  }
  return out;
}

/** The three shapes {@code CoreProjector.projectAccount} actually derives a grant for. */
function derivedGrant(role: AccountRole, hasOrg: boolean): string | null {
  if (role === "ADMIN" && !hasOrg) return "owner of the whole platform";
  if (role === "TENANT_ADMIN" && hasOrg) return "admin of their organisation";
  if (role === "VIEWER" && hasOrg) return "viewer of their organisation";
  return null;
}

/** A human sentence for why a shape derives nothing, so the row can explain itself. */
export function derivesNothingReason(role: AccountRole, hasOrg: boolean): string | null {
  if (derivedGrant(role, hasOrg) !== null) return null;
  if (role === "ADMIN" && hasOrg) {
    return "an admin attached to one organisation is a shape the gateway does not turn into "
      + "access - they would be able to sign in and see nothing";
  }
  if (!hasOrg) {
    return `a ${role.toLowerCase().replace("_", " ")} with no organisation has nothing to be `
      + "given access to";
  }
  return "this combination does not produce any access on its own";
}

export function planOnboarding(
  people: DraftPerson[],
  existing: Account[],
  scopeName: (id: string) => string | null,
): Plan {
  const taken = new Set(existing.map((a) => a.username.trim().toLowerCase()));
  const seen = new Set<string>();
  const rows: PlanRow[] = [];

  for (const person of people) {
    const uname = person.username.trim();
    const lower = uname.toLowerCase();
    const hasOrg = !!person.orgId && !person.orgId.startsWith("?");

    let status: RowStatus = "create";
    let problem: string | undefined;

    if (!USERNAME_OK.test(uname)) {
      status = "invalid";
      problem = "a username must be 2 to 64 characters, letters, digits, dot, dash or underscore";
    } else if (person.orgId.startsWith("?")) {
      status = "invalid";
      problem = `no organisation is called "${person.orgId.slice(1)}"`;
    } else if (taken.has(lower)) {
      status = "conflict";
      problem = "an account with this name already exists - names are the login, so they cannot repeat";
    } else if (seen.has(lower)) {
      status = "conflict";
      problem = "this name appears twice in your list";
    }
    seen.add(lower);

    const explicitName = person.scopeId ? scopeName(person.scopeId) : null;
    rows.push({
      key: person.key,
      person,
      status,
      problem,
      derived: derivedGrant(person.role, hasOrg),
      derivesNothing: derivedGrant(person.role, hasOrg) === null,
      explicit: person.scopeId
        ? `${person.scopeRole.toLowerCase()} of ${explicitName ?? "the chosen level"}`
        : null,
    });
  }

  return {
    rows,
    creates: rows.filter((r) => r.status === "create").length,
    problems: rows.filter((r) => r.status !== "create").length,
  };
}

/**
 * A password for a new account.
 *
 * <p>Generated in the browser from {@code crypto.getRandomValues} - never sent anywhere except as
 * the account's own password, never stored by this page, and shown exactly once. There is no
 * force-change mechanism in the gateway to lean on, so the copy has to carry that instead.
 */
export function generatePassword(length = 20): string {
  // Deliberately no lookalike characters: these get read off a screen and typed by hand.
  const alphabet = "abcdefghijkmnopqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789-_";
  const bytes = new Uint32Array(length);
  crypto.getRandomValues(bytes);
  return Array.from(bytes, (b) => alphabet[b % alphabet.length]).join("");
}

export interface AppliedRow {
  key: string;
  username: string;
  ok: boolean;
  /** Present on success: the one-time password to hand over. */
  password?: string;
  /** Present on success when an explicit grant was added too. */
  granted?: boolean;
  /** Present on failure, verbatim from the server. */
  error?: string;
  /** The account was created but its grant failed - a partial row, called out as such. */
  partial?: boolean;
}

interface CreatedAccount { id: string; username: string; role: string; enabled: boolean }

export const onboarding = {
  createAccount: (username: string, password: string, role: AccountRole, orgId: string | null) =>
    api<CreatedAccount>("/admin/users", {
      method: "POST",
      body: { username, password, role, org_id: orgId },
    }),
};

/** Every scope in the tree, flattened, for the picker and for naming a scope in the plan. */
export function flattenScopes(node: ScopeNode | undefined,
                              depth = 0,
                              out: { node: ScopeNode; depth: number; path: string }[] = [],
                              trail: string[] = []) {
  if (!node) return out;
  const path = [...trail, node.name];
  out.push({ node, depth, path: path.join(" / ") });
  for (const c of node.children ?? []) flattenScopes(c, depth + 1, out, path);
  return out;
}


/**
 * A worked example built from the deployment's OWN organisations.
 *
 * <p>A greyed placeholder disappears the moment someone types and cannot be told apart from real
 * input, so it teaches nothing. This fills the box with a line of each shape - a bare name, a name
 * with a role, a name with a role and an organisation - against organisations that actually exist
 * here, so the reader can edit a working example rather than compose one from a format description.
 */
export function exampleRoster(orgs: { name: string }[]): string {
  const a = orgs[0]?.name;
  const b = orgs[1]?.name ?? a;
  if (!a) return "srinivas\nsrinivas.ops, ADMIN";
  return [
    "srinivas",
    `srinivas.lead, TENANT_ADMIN, ${a}`,
    `srinivas.audit, VIEWER, ${b}`,
  ].join("\n");
}

/**
 * What one person ends up with, in one sentence, from the settings as they stand.
 *
 * <p>Answers the question the compose step could not: "if I press this, what happens?" Every other
 * signal on that step describes an input rather than an outcome.
 */
export function outcomeSentence(role: AccountRole, orgName: string | null,
                                scopeName: string | null, scopeRole: GrantRole): string {
  const derived = derivedGrant(role, !!orgName);
  if (!derived && !scopeName) {
    return "will be able to sign in, but will not be able to see anything";
  }
  const parts = ["will be able to sign in"];
  if (derived === "owner of the whole platform") {
    parts.push("as an owner of the whole platform");
  } else if (derived && orgName) {
    parts.push(`as ${derived.startsWith("admin") ? "an admin" : "a viewer"} of ${orgName}`);
  }
  if (scopeName) parts.push(`${derived ? "and " : ""}as ${scopeRole.toLowerCase()} of ${scopeName}`);
  return parts.join(" ");
}
