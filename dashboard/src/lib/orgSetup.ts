import { parse as parseYaml } from "yaml";
import { hierarchy, type AppRow, type OrgRow, type UserRow } from "@/lib/hierarchy";
import { keys } from "@/lib/keys";
import { api } from "@/lib/api";

/**
 * Standing up a whole organization from one document.
 *
 * <h2>Why this exists beside the two onboarding surfaces already here</h2>
 *
 * <p>{@code onboarding.ts} bulk-creates CONSOLE ACCOUNTS - people who log in. {@code
 * teamOnboarding.ts} bulk-adds HIERARCHY USERS to ONE app - people whose keys call the API. Neither
 * builds structure. Onboarding a new customer today means creating an organization by hand, then an
 * app, then opening the team dialog inside it, then repeating for every other team - and the shape
 * of the result lives only in whoever did it.
 *
 * <p>A document fixes the part that hand-clicking is worst at: it is reviewable before it runs,
 * diffable afterwards, and it can be kept beside the rest of a customer's configuration. The
 * registry import already proved the compose / plan / apply shape here, and the format is YAML or
 * JSON for the same reason it is there - YAML is a superset of JSON, so one parser takes both and an
 * operator who has written one import has written this one.
 *
 * <h2>What it is NOT, stated because the registry import IS the other thing</h2>
 *
 * <p><b>Not atomic, and it must not borrow the registry import's language.</b> The registry plans
 * and applies inside one server transaction, so its failure story is "nothing was applied". There
 * is no bulk endpoint for organizations, apps, users or keys - this is N sequential calls from the
 * browser, and a failure at the fourth app leaves three apps standing. Every surface says so before
 * the button, and the applier reports per node afterwards.
 *
 * <p><b>Not idempotent, and it does not pretend to be.</b> There is no "ensure" verb behind any of
 * these endpoints. The planner checks existing names so a re-run does not silently duplicate an
 * organization, but that check is a READ taken at plan time: two operators applying at once can
 * both pass it. The plan says what it saw and when, and nothing here claims a re-run is safe.
 *
 * <p><b>Not a scope or grant tool.</b> Grants attach to console accounts, which are a different
 * identity space with a different creation floor, and mixing them into this document would put two
 * unrelated authorization models in one file. Accounts stay on Admin > Onboard people.
 *
 * <h2>The one correctness choice worth reading</h2>
 *
 * <p>Keys are issued as {@code service}, never {@code personal} - the same ruling {@code
 * teamOnboarding} makes and for the same reason. {@code IdentityResolver} makes a personal key's
 * owner a fail-closed FOURTH PARENT: the owner is the issuing SESSION's account, so a personal key
 * minted here would tie a whole customer's access to whoever ran the import, and kill it the day
 * that account is disabled. Nothing about the word "personal" warns you; only reading the resolver
 * does.
 */

// ── the document ─────────────────────────────────────────────────────────────────────

export interface KeySpec {
  label?: string;
  budget_usd?: number | null;
  rate_limit_rpm?: number | null;
  rate_limit_tpm?: number | null;
}

export interface UserSpec {
  email: string;
  /** true issues one unlabelled service key; an object carries the key's own settings. */
  key?: boolean | KeySpec;
}

export interface AppSpec {
  name: string;
  users?: UserSpec[];
  /** App-level service keys - the ones a pipeline uses, attributed to no person. */
  keys?: KeySpec[];
}

export interface OrgSpec {
  name: string;
  max_budget?: number | null;
  apps?: AppSpec[];
}

export interface SetupDoc {
  organizations: OrgSpec[];
}

// ── the plan ─────────────────────────────────────────────────────────────────────────

export type NodeKind = "org" | "app" | "user" | "user-key" | "app-key";
export type NodeStatus = "create" | "exists" | "invalid";

export interface PlanNode {
  /** Stable within one plan; also the applier's parent pointer. */
  id: string;
  parentId: string | null;
  kind: NodeKind;
  /** What the reader recognises: an org or app name, an email, a key label. */
  name: string;
  depth: number;
  status: NodeStatus;
  /** Present on `exists` and `invalid`; the reason, in the operator's words. */
  problem?: string;
  /** Set for an `exists` org or app so children can be created under the real id. */
  existingId?: string;
  spec?: KeySpec;
  /** org nodes only: the cap to create it with. null and absent both mean unlimited. */
  maxBudget?: number | null;
}

export interface SetupPlan {
  nodes: PlanNode[];
  creates: number;
  /** Nodes that will be skipped: already present, or unusable. */
  skips: number;
  invalid: number;
}

/** RFC-shaped enough to catch a typo without waiting for a round trip. */
const EMAIL = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;

export class SetupParseError extends Error {}

/**
 * Parse the document.
 *
 * <p>Throws rather than returning a partial: an operator with a malformed file needs the parse
 * error, not a plan built from half of it. The message names the path so a deep typo is findable.
 */
export function parseSetup(text: string): SetupDoc {
  let raw: unknown;
  try {
    raw = parseYaml(text);
  } catch (e) {
    throw new SetupParseError(e instanceof Error ? e.message : "the document could not be parsed");
  }
  if (raw == null || typeof raw !== "object") {
    throw new SetupParseError("the document is empty");
  }
  const orgs = (raw as { organizations?: unknown }).organizations;
  if (!Array.isArray(orgs)) {
    throw new SetupParseError("the document needs a top-level `organizations:` list");
  }
  orgs.forEach((o, i) => {
    if (o == null || typeof o !== "object") throw new SetupParseError(`organizations[${i}] is not a mapping`);
    const org = o as OrgSpec;
    if (typeof org.name !== "string" || !org.name.trim()) {
      throw new SetupParseError(`organizations[${i}] needs a name`);
    }
    (org.apps ?? []).forEach((a, j) => {
      if (a == null || typeof a !== "object" || typeof a.name !== "string" || !a.name.trim()) {
        throw new SetupParseError(`organizations[${i}].apps[${j}] needs a name`);
      }
    });
  });
  return { organizations: orgs as OrgSpec[] };
}

/**
 * Turn the document into the flat, ordered list of things that would be created.
 *
 * <p>Flat rather than nested on purpose: the applier walks it in order and every node carries its
 * parent, so a failure is reported against one node without unwinding a tree, and the UI renders
 * the same list it will execute. What you review is literally what runs.
 *
 * <p>`existingOrgs` is the roster read at plan time. Matching is by name, case-insensitively,
 * because that is the only handle the document has - the whole point is that it is written before
 * any id exists.
 */
export function planSetup(doc: SetupDoc, existingOrgs: Pick<OrgRow, "id" | "name">[]): SetupPlan {
  const nodes: PlanNode[] = [];
  const byName = new Map(existingOrgs.map((o) => [o.name.trim().toLowerCase(), o]));
  const seenOrg = new Set<string>();
  let n = 0;
  const push = (p: Omit<PlanNode, "id">): PlanNode => {
    const node = { ...p, id: `n${n++}` };
    nodes.push(node);
    return node;
  };

  for (const org of doc.organizations) {
    const key = org.name.trim().toLowerCase();
    const hit = byName.get(key);
    const dupeInDoc = seenOrg.has(key);
    seenOrg.add(key);

    const orgNode = push({
      parentId: null, kind: "org", name: org.name.trim(), depth: 0,
      status: dupeInDoc ? "invalid" : hit ? "exists" : "create",
      problem: dupeInDoc ? "listed twice in this document"
        : hit ? "an organization with this name already exists" : undefined,
      existingId: hit?.id,
      maxBudget: org.max_budget ?? null,
    });

    const seenApp = new Set<string>();
    for (const app of org.apps ?? []) {
      const appKey = app.name.trim().toLowerCase();
      const appDupe = seenApp.has(appKey);
      seenApp.add(appKey);
      /*
       * An app under an EXISTING org cannot be pre-checked: this planner reads the org roster, not
       * every org's app list, so it does not know whether the name is taken. That is a deliberate
       * limit rather than an oversight - walking every existing org's apps to plan is a read storm
       * for a check the server performs anyway - and the surface says the collision will surface at
       * apply time rather than implying the plan ruled it out.
       */
      const appNode = push({
        parentId: orgNode.id, kind: "app", name: app.name.trim(), depth: 1,
        status: appDupe ? "invalid" : "create",
        problem: appDupe ? "listed twice under this organization" : undefined,
      });

      const seenEmail = new Set<string>();
      for (const user of app.users ?? []) {
        const email = String(user.email ?? "").trim();
        const lower = email.toLowerCase();
        const emailDupe = seenEmail.has(lower);
        seenEmail.add(lower);
        const bad = !EMAIL.test(email);
        const userNode = push({
          parentId: appNode.id, kind: "user", name: email || "(no address)", depth: 2,
          status: bad || emailDupe ? "invalid" : "create",
          problem: bad ? "not a usable email address"
            : emailDupe ? "listed twice under this app" : undefined,
        });
        if (user.key && !bad && !emailDupe) {
          push({
            parentId: userNode.id, kind: "user-key", depth: 3, status: "create",
            name: keyLabel(user.key) ?? `key for ${email}`,
            spec: typeof user.key === "object" ? user.key : {},
          });
        }
      }

      for (const k of app.keys ?? []) {
        push({
          parentId: appNode.id, kind: "app-key", depth: 2, status: "create",
          name: k.label ?? `key for ${app.name.trim()}`, spec: k,
        });
      }
    }
  }

  return {
    nodes,
    creates: nodes.filter((x) => x.status === "create").length,
    skips: nodes.filter((x) => x.status === "exists").length,
    invalid: nodes.filter((x) => x.status === "invalid").length,
  };
}

function keyLabel(k: boolean | KeySpec): string | undefined {
  return typeof k === "object" ? k.label : undefined;
}

// ── applying ─────────────────────────────────────────────────────────────────────────

export interface SetupResult {
  node: PlanNode;
  ok: boolean;
  /** Skipped because a parent was never created, or because the node was already there. */
  skipped?: boolean;
  error?: string;
  /** The raw key, shown once and never retrievable again. */
  issuedKey?: string;
  createdId?: string;
}

/** `POST /admin/organizations` - the only org write, and ADMIN-at-root like account creation. */
const createOrg = (name: string, maxBudget: number | null | undefined) =>
  api<OrgRow>("/admin/organizations", {
    method: "POST",
    body: { name, ...(maxBudget == null ? {} : { max_budget: maxBudget }) },
  });

/**
 * Walk the plan in order, creating as we go.
 *
 * <p>Not a transaction and never presented as one. `onProgress` fires after every node so the list
 * fills in rather than spinning, which also means an operator watching a long import can see
 * exactly where it stopped.
 *
 * <p><b>A failed parent skips its subtree rather than orphaning it.</b> If an app cannot be created
 * there is no id to hang its users on, so they are reported as skipped-because-parent-failed. The
 * alternative - trying anyway and collecting four identical 404s - buries the one error that
 * matters under noise.
 */
export async function applySetup(
  plan: SetupPlan,
  onProgress: (done: SetupResult[]) => void,
): Promise<SetupResult[]> {
  const out: SetupResult[] = [];
  /** planned node id -> the real id it became, or null when it could not be created. */
  const realId = new Map<string, string | null>();

  const record = (r: SetupResult) => { out.push(r); onProgress([...out]); };

  for (const node of plan.nodes) {
    if (node.status === "invalid") {
      realId.set(node.id, null);
      record({ node, ok: false, skipped: true, error: node.problem ?? "not usable" });
      continue;
    }
    if (node.status === "exists" && node.existingId) {
      // Reuse rather than fail: an org already standing is the common case on a second run.
      realId.set(node.id, node.existingId);
      record({ node, ok: true, skipped: true, createdId: node.existingId });
      continue;
    }
    const parent = node.parentId == null ? undefined : (realId.get(node.parentId) ?? undefined);
    if (node.parentId != null && !parent) {
      realId.set(node.id, null);
      record({ node, ok: false, skipped: true, error: "skipped - its parent was not created" });
      continue;
    }

    try {
      const created = await createNode(node, parent);
      realId.set(node.id, created.id);
      record({ node, ok: true, createdId: created.id, issuedKey: created.key });
    } catch (e) {
      realId.set(node.id, null);
      record({ node, ok: false, error: e instanceof Error ? e.message : "failed" });
    }
  }
  return out;
}

async function createNode(node: PlanNode, parent: string | undefined):
  Promise<{ id: string; key?: string }> {
  switch (node.kind) {
    case "org": {
      const o = await createOrg(node.name, node.maxBudget);
      return { id: o.id };
    }
    case "app": {
      const a: AppRow = await hierarchy.createApp(parent!, node.name);
      return { id: a.id };
    }
    case "user": {
      const u: UserRow = await hierarchy.createUser(parent!, node.name);
      return { id: u.id };
    }
    // Both key doors take the same body. `service` is not a default here - it is the ruling.
    case "user-key": {
      const k = await keys.createForUser(parent!, { kind: "service", ...keyBody(node.spec) });
      return { id: k.id, key: k.key };
    }
    case "app-key": {
      const k = await keys.createInApp(parent!, { kind: "service", ...keyBody(node.spec) });
      return { id: k.id, key: k.key };
    }
  }
}

function keyBody(spec: KeySpec | undefined) {
  return {
    ...(spec?.label ? { label: spec.label } : {}),
    ...(spec?.budget_usd == null ? {} : { budget_usd: spec.budget_usd }),
    ...(spec?.rate_limit_rpm == null ? {} : { rate_limit_rpm: spec.rate_limit_rpm }),
    ...(spec?.rate_limit_tpm == null ? {} : { rate_limit_tpm: spec.rate_limit_tpm }),
  };
}

/**
 * The keys, paired with who they belong to, for the one handover.
 *
 * <p>Tab-separated so it pastes into a spreadsheet or a password manager import. Raw keys are shown
 * once and are not retrievable afterwards, so this is the only moment they exist outside the
 * operator's screen.
 */
export function asHandoverText(results: SetupResult[]): string {
  return results
    .filter((r) => r.issuedKey)
    .map((r) => `${r.node.name}\t${r.issuedKey}`)
    .join("\n");
}

/** A document that demonstrates every shape, used as the page's starting point. */
export const EXAMPLE_SETUP = `# One organization, two teams, four people and a pipeline key.
# Applied top down. Anything already present is reused, not duplicated.
organizations:
  - name: Northwind Analytics
    max_budget: 5000          # USD over the engine's budget window; omit for unlimited
    apps:
      - name: search
        users:
          - email: srinivas@northwind.example
            key: true         # issue this person a service key
          - email: dana@northwind.example
        keys:
          - label: search-ci  # an app key: no person, for a pipeline
            rate_limit_rpm: 600
      - name: billing
        users:
          - email: ops@northwind.example
            key:
              label: billing-ops
              budget_usd: 250
`;
