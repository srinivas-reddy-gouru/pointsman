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
}

export interface NavSection {
  key: "connect" | "control" | "observe" | "admin";
  label: string;
  icon: LucideIcon;
  visible: (me: Me) => boolean;
  pages: NavPage[];
}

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
      { label: "Providers", path: "/connect/providers" },
      { label: "Models", path: "/connect/models" },
      { label: "API keys", path: "/connect/keys" },
    ],
  },
  {
    key: "control",
    label: "Control",
    icon: SlidersHorizontal,
    visible: isOrgManager,
    pages: [
      { label: "Routing", path: "/control/routing" },
      { label: "Guardrails", path: "/control/guardrails" },
      { label: "Budgets & limits", path: "/control/budgets" },
      { label: "Cache", path: "/control/cache" },
    ],
  },
  {
    key: "observe",
    label: "Observe",
    icon: Telescope,
    visible: () => true,
    pages: [
      { label: "Overview", path: "/observe/overview" },
      { label: "Requests", path: "/observe/requests" },
      { label: "Learning", path: "/observe/learning" },
    ],
  },
  {
    key: "admin",
    label: "Admin",
    icon: ShieldCheck,
    visible: (me) => isOrgManager(me) || managesAWorkspace(me),
    pages: [
      { label: "Organizations", path: "/admin-area/organizations" },
      { label: "Workspaces", path: "/admin-area/workspaces" },
      { label: "Accounts", path: "/admin-area/accounts" },
      { label: "Audit log", path: "/admin-area/audit" },
    ],
  },
];

/** The sections this account's nav shows (cosmetic; server is the gate). */
export function visibleSections(me: Me): NavSection[] {
  return NAV_SECTIONS.filter((s) => s.visible(me));
}

/** Where to land after login: the first visible section's first page. */
export function homePath(me: Me): string {
  const first = visibleSections(me)[0];
  return first ? first.pages[0].path : "/observe/overview";
}
