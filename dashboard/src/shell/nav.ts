import type { Me } from "@/lib/api";
import { Plug, SlidersHorizontal, Telescope, ShieldCheck, type LucideIcon } from "lucide-react";

/**
 * The four sections (design doc) with role-aware visibility.
 *
 * COSMETIC ONLY — this trims the nav to what the role can meaningfully reach;
 * the real gate is P1a's server-side scoping. Never add a capability here
 * that the server doesn't enforce.
 *
 * Visibility model (mirrors WorkspaceScope's action table):
 *  · Connect (providers/models/keys)      — anyone who can create keys: ADMIN,
 *    TENANT_ADMIN, or any workspace membership (MEMBER's "use" power).
 *    VIEWER without memberships reads via Observe instead.
 *  · Control (routing/guardrails/budgets) — org-level management: ADMIN, TENANT_ADMIN.
 *  · Observe (overview/requests/learning) — everyone; org-wide read is every role's floor.
 *  · Admin (orgs/workspaces/accounts/audit) — ADMIN, TENANT_ADMIN, or a
 *    WORKSPACE_ADMIN membership (manages their workspace's members).
 */

export interface NavPage {
  label: string;
  path: string;
  /** Slice 1a — a role-scoped label (the hierarchy root reads Organizations / Apps / Keys by role). */
  labelFor?: (me: Me) => string;
  /** Per-item visibility (D1). Absent = inherits the section's visibility. */
  visible?: (me: Me) => boolean;
}

export interface NavSection {
  key: "connect" | "control" | "observe" | "admin";
  label: string;
  icon: LucideIcon;
  visible: (me: Me) => boolean;
  pages: NavPage[];
}

const isGlobalAdmin = (me: Me) => me.role === "ADMIN";
const isOrgManager = (me: Me) => me.role === "ADMIN" || me.role === "TENANT_ADMIN";
const hasMembership = (me: Me) => me.workspaces.length > 0;
const managesAWorkspace = (me: Me) =>
  me.workspaces.some((w) => w.role === "WORKSPACE_ADMIN");

export const NAV_SECTIONS: NavSection[] = [
  {
    key: "connect",
    label: "Connect",
    icon: Plug,
    visible: (me) => isOrgManager(me) || hasMembership(me),
    pages: [
      // D1: the registry is ADMIN-gated server-side, so its two nav items are
      // ADMIN-only (cosmetic — the @PreAuthorize is the real gate). API keys
      // stay visible to everyone in the section: they're org/workspace-scoped,
      // genuinely the caller's own.
      { label: "Get started", path: "/connect/start" },
      { label: "Providers", path: "/connect/providers", visible: isGlobalAdmin },
      { label: "Models", path: "/connect/models", visible: isGlobalAdmin },
      { label: "Model catalog", path: "/connect/catalog" },
      // A real call needs a key the caller pastes, not a role - so this is not admin-gated either.
      { label: "Playground", path: "/connect/playground" },
      { label: "API keys", path: "/connect/keys" },
      // C2: the import wizard — both endpoints are ADMIN-gated server-side (D1 cosmetic)
      { label: "Import", path: "/connect/import", visible: isGlobalAdmin },
    ],
  },
  {
    key: "control",
    label: "Control",
    icon: SlidersHorizontal,
    visible: isOrgManager,
    pages: [
      { label: "Configuration delivery", path: "/control/delivery", visible: isGlobalAdmin },
      { label: "Jev setup", path: "/control/jev", visible: isGlobalAdmin },
      { label: "Quality routing", path: "/control/quality", visible: isGlobalAdmin },
      { label: "Operational readiness", path: "/control/readiness", visible: isGlobalAdmin },
      { label: "Capacity & tuning", path: "/control/capacity", visible: isGlobalAdmin },
      { label: "Configuration studio", path: "/control/studio", visible: isGlobalAdmin },
      // P5a (RULED): engine config is operator-global — the P4b Overview logic. All four are
      // ADMIN-only (D1 cosmetic; the server gate is real); the section auto-drops for others.
      // P7-polish note: a TENANT_ADMIN's own-org limits should eventually surface read-only
      // on a page they DO see.
      // The configuration revamp's home: the pipeline, with the standing probe. Leads the
      // section so the first thing an operator sees is the journey, not a menu.
      { label: "Canvas", path: "/control/canvas", visible: isGlobalAdmin },
      { label: "Routing", path: "/control/routing", visible: isGlobalAdmin },
      // P5c: Guardrails is the one Control page a TENANT_ADMIN reaches — the RESTRICT-ONLY tenant
      // panel (own-org). ADMIN gets the global editor at the same path (the page branches by role).
      { label: "Guardrails", path: "/control/guardrails", visible: isOrgManager },
      { label: "Budgets & limits", path: "/control/budgets", visible: isGlobalAdmin },
      { label: "Cache", path: "/control/cache", visible: isGlobalAdmin },
      // Retention-b: the tenant's own data-retention page — org-voiced, so it needs an orgId
      // (an ADMIN variant belongs in the org drill, a named follow-on, not here).
      { label: "Data retention", path: "/control/retention",
        visible: (me) => me.role === "TENANT_ADMIN" && !!me.orgId },
      // 16 Oct 2026: the tenant's default model, org-voiced like retention; an ADMIN reaches it from the org roster
      { label: "Model defaults", path: "/control/model-defaults",
        visible: (me) => me.role === "TENANT_ADMIN" && !!me.orgId },
    ],
  },
  {
    key: "observe",
    label: "Observe",
    icon: Telescope,
    visible: () => true,
    pages: [
      // P4b (RULED): global metrics carry no tenant labels — the Overview is the
      // operator's view; a tenant's world is Requests (cosmetic — the 403 is the gate).
      { label: "Overview", path: "/observe/overview", visible: isGlobalAdmin },
      // Phase B: the LEDGER-backed dashboard — org-labeled data, so every role sees their own
      { label: "Analytics", path: "/observe/analytics" },
      // Slice 3b: the flat spend-vs-budget ops view — org-scoped for a tenant, cross-tenant for an operator
      { label: "Budget usage", path: "/observe/budget-usage" },
      { label: "Budget trust", path: "/observe/budget-trust", visible: isGlobalAdmin },
      { label: "Investigate request", path: "/observe/investigate" },
      { label: "Budget recovery", path: "/observe/recovery", visible: isGlobalAdmin },
      { label: "Requests", path: "/observe/requests" },
      // P6a: the bandit decision feed — org-labeled (the tenant column is the org), so every role sees
      // their own learning-routed decisions; an operator sees cross-tenant.
      { label: "Learning", path: "/observe/learning" },
      // P6b: what the router believes right now, per workload — the in-memory registry read.
      { label: "Belief state", path: "/observe/belief" },
      // P6c: the time view — share-of-traffic, settled-only reward, and the explore/exploit mix.
      { label: "Convergence", path: "/observe/convergence" },
      // GR-7: degraded-mode visibility — operator-global (the server rejects non-ADMIN; D1 cosmetic).
      { label: "Guardrail health", path: "/observe/guardrail-health", visible: isGlobalAdmin },
    ],
  },
  {
    key: "admin",
    label: "Admin",
    icon: ShieldCheck,
    visible: (me) => isOrgManager(me) || managesAWorkspace(me),
    pages: [
      // Slice 1a — the hierarchy drill root. One entry, role-scoped: an ADMIN enters at the org
      // roster, a TENANT_ADMIN at their org's Apps, a WORKSPACE_ADMIN at their app's Keys. Apps
      // are reached by drilling, not a separate top-level page. /admin-area resolves the root.
      { label: "Organizations", path: "/admin-area",
        labelFor: (me) => me.role === "ADMIN" ? "Organizations" : me.role === "TENANT_ADMIN" ? "Apps" : "Keys" },
      // Arc A - the tree's own vocabulary; the org/app/user/key drill stays as the
      // compatibility surface. ADMIN-visible like the roster (the server gate is real).
      { label: "Scope tree", path: "/admin-area/scopes",
        visible: (me) => me.role === "ADMIN" },
      // Creating an account is OWNER-at-root on the server (AdminController.createUser), which
      // today only a global ADMIN holds - so the nav gate matches rather than showing an entry
      // that would 403 on its first write.
      { label: "Onboard people", path: "/admin-area/onboard",
        visible: (me) => me.role === "ADMIN" },
      // Same gate, same reason: POST /admin/organizations is ADMIN-at-root
      // (AdminController.createOrganization), so anyone below it would 403 on the first node.
      { label: "Set up an organization", path: "/admin-area/setup",
        visible: (me) => me.role === "ADMIN" },
      { label: "Login accounts", path: "/admin-area/accounts", visible: isGlobalAdmin },
      { label: "Workspace members", path: "/admin-area/members" },
      { label: "Audit history", path: "/admin-area/audit", visible: isGlobalAdmin },
      // Account lifecycle management remains a follow-up to onboarding.
    ],
  },
];

/** A section's pages this account may see (per-item D1 filter applied). */
export function visiblePages(section: NavSection, me: Me): NavPage[] {
  return section.pages.filter((p) => !p.visible || p.visible(me));
}

/**
 * The sections this account's nav shows, each already trimmed to its visible
 * pages (cosmetic; the server is the gate). A section with all pages hidden
 * drops out entirely.
 */
export function visibleSections(me: Me): NavSection[] {
  return NAV_SECTIONS
    .filter((s) => s.visible(me))
    .map((s) => ({ ...s, pages: visiblePages(s, me) }))
    .filter((s) => s.pages.length > 0);
}

/** Where to land after login: the first visible section's first visible page. */
export function homePath(me: Me): string {
  const first = visibleSections(me)[0];
  return first ? first.pages[0].path : "/observe/overview";
}

/**
 * Which nav path is the active one for a given location: the LONGEST nav path that the location
 * sits under, matched on segment boundaries.
 *
 * <p>Why not NavLink's own `isActive`. It matches by prefix, so "/admin-area" lit up for
 * "/admin-area/scopes" and "/admin-area/onboard" too - two highlighted items at once. Passing
 * `end` to every item would fix that and break the drill: Organizations lives at "/admin-area" and
 * MUST stay lit while you are at "/admin-area/orgs/{id}/apps/{id}/users", which is its own subtree
 * and has no nav entry of its own.
 *
 * <p>Longest-match satisfies both. A location under a deeper nav path belongs to that path; a
 * location under only the shallow one still belongs to the shallow one.
 */
export function activeNavPath(pathname: string, paths: string[]): string | null {
  let best: string | null = null;
  for (const path of paths) {
    const under = pathname === path
      || pathname.startsWith(path.endsWith("/") ? path : path + "/");
    if (under && (best === null || path.length > best.length)) best = path;
  }
  return best;
}
