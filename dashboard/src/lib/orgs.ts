import { api } from "@/lib/api";

/**
 * Organizations client (thin — keys hang off an org). Used to resolve which org a key issues
 * under: a TENANT_ADMIN uses their own me.orgId; a global ADMIN (orgId=null) picks from this
 * list. GET /admin/organizations is ADMIN-only server-side.
 */
export type BudgetWindow = "DAILY" | "WEEKLY" | "MONTHLY";

export interface Organization {
  id: string;
  name: string;
  max_budget: number | null;
  /* P5a: the full limit truth (additive wire widening) */
  rpm_limit: number | null;
  tpm_limit: number | null;
  concurrency_limit: number | null;
  budget_window: BudgetWindow | null;
  status: string;
  created_at: string;
}

/** The five-field REPLACE (null = uncapped) — rides the audited, fan-out-invalidating service. */
export interface OrgLimits {
  rpm_limit: number | null;
  tpm_limit: number | null;
  max_budget: number | null;
  concurrency_limit: number | null;
  budget_window: BudgetWindow | null;
}

export const orgs = {
  list: () => api<Organization[]>("/admin/organizations"),
  create: (name: string) =>
    api<Organization>("/admin/organizations", { method: "POST", body: { name } }),
  updateLimits: (orgId: string, limits: OrgLimits) =>
    api<Organization>(`/admin/organizations/${orgId}/limits`, { method: "PUT", body: limits }),
};
