import { api } from "@/lib/api";
import type { PageData } from "@/components/hierarchy/PaginatedTable";

/**
 * Slice 3b — the "Budget usage" ops-view client. Reads {@code GET /admin/ops/spend}: one entity type,
 * ranked/filtered on the rollup's indexed columns, for the most recent rolled-up window. The response is
 * the shared page envelope ({items, page, size, total_items, total_pages}) plus a page-level
 * {@code rollup_as_of} — so the PaginatedTable consumes it like every other list, and the header can show
 * "as of HH:MM". Role-scoping is the SERVER's job (org_id is server-injected for a non-ADMIN); this client
 * just addresses the view. snake_case, through api<T>() like the rest.
 */

export type OpsEntityType = "ORG" | "APP" | "USER" | "KEY";
export type OpsFilter = "all" | "over" | "near" | "uncapped";
export type OpsSort = "util" | "spend";

/** One ops-view row. {@code effective_usd == null} ⇒ uncapped → the bar renders no track (M-BAR-NO-FAKE-ZERO). */
export interface OpsSpendRow {
  entity_type: OpsEntityType;
  entity_id: string;
  name: string;
  org_id: string | null;
  org_name: string | null;
  app_id: string | null;
  user_id: string | null;
  spend_usd: number;
  effective_usd: number | null;
  utilization: number | null;
}

/** The page envelope + the page-level freshness. {@code rollup_as_of == null} ⇒ the job has never run. */
export interface OpsSpendPage extends PageData<OpsSpendRow> {
  rollup_as_of: string | null;
}

export interface OpsSpendParams {
  entity_type: OpsEntityType;
  filter?: OpsFilter;
  sort?: OpsSort;
  search?: string;
  /** ADMIN-only narrowing; ignored server-side for a non-ADMIN (their org is server-injected). */
  org?: string;
  page?: number;
  size?: number;
}

function qs(p: OpsSpendParams): string {
  const q = new URLSearchParams();
  q.set("entity_type", p.entity_type);
  if (p.filter && p.filter !== "all") q.set("filter", p.filter);
  if (p.sort) q.set("sort", p.sort);
  if (p.search && p.search.trim()) q.set("search", p.search.trim());
  if (p.org) q.set("org", p.org);
  if (p.page !== undefined) q.set("page", String(p.page));
  if (p.size !== undefined) q.set("size", String(p.size));
  return `?${q.toString()}`;
}

export const ops = {
  spend: (p: OpsSpendParams) => api<OpsSpendPage>(`/admin/ops/spend${qs(p)}`),
};

/**
 * The Observe → Control bridge: where a row drills to. Each entity lands on the list where its OWN budget
 * is editable — i.e. its parent's drill level (an app's editable row lives in its org's Apps list). Built
 * from the row's denormalized D3 chain (no extra fetch). A ragged row missing an ancestor id (an org-direct
 * user/key) falls back to the nearest reachable list — never a dead link.
 */
export function drillTo(row: OpsSpendRow): string | null {
  const { org_id, app_id, user_id } = row;
  switch (row.entity_type) {
    case "ORG":
      return "/admin-area/orgs";                                     // the roster — org rows carry the editor
    case "APP":
      return org_id ? `/admin-area/orgs/${org_id}/apps` : null;      // the app's editable row lives here
    case "USER":
      // an app-scoped user's editable row is in its app's Users list; an org-direct user has no such list yet
      return org_id && app_id ? `/admin-area/orgs/${org_id}/apps/${app_id}/users`
        : org_id ? `/admin-area/orgs/${org_id}/apps` : null;
    default: // KEY
      if (org_id && app_id && user_id) return `/admin-area/orgs/${org_id}/apps/${app_id}/users/${user_id}/keys`;
      if (org_id && app_id) return `/admin-area/orgs/${org_id}/apps/${app_id}/keys`;
      return org_id ? `/admin-area/orgs/${org_id}/apps` : null;      // org-direct key → its org's apps
  }
}
