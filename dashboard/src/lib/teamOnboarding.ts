import { hierarchy, type UserRow } from "@/lib/hierarchy";
import { keys, type IssuedKey } from "@/lib/keys";

/**
 * Adding a team's people in one pass: parsing a list of email addresses, planning what each will
 * do, and applying it one at a time.
 *
 * <h2>Why this is the path that scales, and the account importer is not</h2>
 *
 * <p>Creating a CONSOLE ACCOUNT requires OWNER at the platform root
 * ({@code AdminController.createUser}), so it can never be delegated - every console human has to
 * go through the gateway operator. That is fine at the scale consoles are actually used: a large
 * customer has dozens of people who log in, not thousands.
 *
 * <p>The thousands are API consumers, and everything they need IS delegable. Creating a hierarchy
 * user is {@code workspaceScope.requireManage} and issuing a key is {@code requireCreate} - both
 * reachable by a team's own workspace admin, with no operator involved and no password anywhere.
 * So the volume path is this one, and it belongs on the team's own page rather than behind an
 * operator-only importer.
 *
 * <h2>The honesty rules, same as the account importer</h2>
 *
 * <p>There is no bulk endpoint, so this is N sequential calls and a failure partway leaves the
 * earlier rows created. And a raw key is returned exactly once - {@code IssuedKey.key} is
 * unrecoverable afterwards - so a row whose user was created but whose key then failed is a
 * PARTIAL, not a failure: re-running it would collide on the email.
 */

export type TeamRowStatus = "create" | "duplicate" | "invalid";

export interface TeamDraft {
  key: string;
  email: string;
}

export interface TeamPlanRow {
  key: string;
  email: string;
  status: TeamRowStatus;
  problem?: string;
}

export interface TeamPlan {
  rows: TeamPlanRow[];
  creates: number;
  problems: number;
}

/**
 * Deliberately permissive: the server validates with {@code @Email} and is the authority. This
 * catches the shapes that are obviously not an address so a reader is not made to wait for a
 * round trip to learn they pasted a name.
 */
const EMAIL_OK = /^[^\s@]+@[^\s@.]+\.[^\s@]+$/;

/**
 * Parses a pasted list. One address per line, or several separated by commas or semicolons -
 * because the realistic source is a paste out of a mail client or a spreadsheet column, and both
 * shapes turn up.
 */
export function parseEmails(text: string): TeamDraft[] {
  const out: TeamDraft[] = [];
  const seenAt: string[] = [];
  for (const raw of text.split(/[\n,;]/)) {
    const line = raw.trim();
    if (!line || line.startsWith("#")) continue;
    // "Srinivas Reddy <srinivas@acme.com>" is what a mail client gives you.
    const angled = /<([^>]+)>/.exec(line);
    const email = (angled ? angled[1] : line).trim();
    if (!email) continue;
    seenAt.push(email);
    out.push({ key: `e${seenAt.length}-${email.toLowerCase()}`, email });
  }
  return out;
}

export function planTeam(drafts: TeamDraft[], existing: Pick<UserRow,"id"|"email">[]): TeamPlan {
  // A hierarchy user's email is nullable - the service accounts under an app have none.
  const taken = new Set(existing.flatMap((u) => u.email ? [u.email.trim().toLowerCase()] : []));
  const seen = new Set<string>();
  const rows: TeamPlanRow[] = [];

  for (const d of drafts) {
    const email = d.email.trim();
    const lower = email.toLowerCase();
    let status: TeamRowStatus = "create";
    let problem: string | undefined;

    if (!EMAIL_OK.test(email)) {
      status = "invalid";
      problem = "this does not look like an email address";
    } else if (taken.has(lower)) {
      status = "duplicate";
      problem = "already on this team";
    } else if (seen.has(lower)) {
      status = "duplicate";
      problem = "listed twice in your paste";
    }
    seen.add(lower);
    rows.push({ key: d.key, email, status, problem });
  }

  return {
    rows,
    creates: rows.filter((r) => r.status === "create").length,
    problems: rows.filter((r) => r.status !== "create").length,
  };
}

export interface TeamResult {
  key: string;
  email: string;
  ok: boolean;
  userId?: string;
  /** The raw key, present ONCE when one was issued. Never re-fetchable. */
  issued?: IssuedKey;
  /** The user exists but their key failed - re-running would collide on the email. */
  partial?: boolean;
  error?: string;
}

/**
 * Applies the plan, one person at a time.
 *
 * <p>Sequential deliberately: there is no bulk endpoint, parallel calls would make the failure
 * report unorderable, and a control plane has no reason to expect a burst. {@code onProgress} is
 * called after each row so the page can show the list filling in rather than a spinner.
 */
export async function applyTeam(
  appId: string,
  plan: TeamPlan,
  opts: { issueKeys: boolean },
  onProgress: (results: TeamResult[]) => void,
): Promise<TeamResult[]> {
  const out: TeamResult[] = [];
  for (const row of plan.rows) {
    if (row.status !== "create") continue;
    try {
      const user = await hierarchy.createUser(appId, row.email);
      const result: TeamResult = { key: row.key, email: row.email, ok: true, userId: user.id };
      if (opts.issueKeys) {
        try {
          // SERVICE, not personal, and this is a correctness choice rather than a naming one.
          // IdentityResolver makes a PERSONAL key's owner a fail-closed FOURTH parent: the owner
          // is the issuing SESSION's account, and the key goes inactive if that account is ever
          // disabled or deleted. Issuing personal keys on a colleague's behalf would therefore
          // tie the whole team's access to whoever happened to run this dialog, and kill all of
          // it the day they leave. A service key carries no owner and is untouched by any
          // account's state, while still being attributed to this user - the server derives app
          // and org from the user id.
          result.issued = await keys.createForUser(user.id, { kind: "service", label: row.email });
        } catch (e) {
          result.partial = true;
          result.error = e instanceof Error ? e.message : "the key could not be issued";
        }
      }
      out.push(result);
    } catch (e) {
      out.push({
        key: row.key, email: row.email, ok: false,
        error: e instanceof Error ? e.message : "could not add this person",
      });
    }
    onProgress([...out]);
  }
  return out;
}

/** A ready-to-hand-over line per person, for the one moment their key is visible. */
export function asHandoverText(results: TeamResult[]): string {
  return results
    .filter((r) => r.ok && r.issued)
    .map((r) => `${r.email}\t${r.issued!.key}`)
    .join("\n");
}
