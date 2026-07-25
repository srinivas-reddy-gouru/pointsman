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

/** The four-metric REPLACE (null = uncapped) — rides the audited, fan-out-invalidating service.
 *  budget_window is NOT part of the body — the API rejects it (V21: the engine window is global). */
export interface OrgLimits {
  rpm_limit: number | null;
  tpm_limit: number | null;
  max_budget: number | null;
  concurrency_limit: number | null;
}

// Retention-b: what is ACTUALLY kept — every effective resolved SERVER-side (the two-effectives
// law: this client carries the values; the page renders them and never recomputes a cap).
export interface RetentionEffective {
  configured: number | null;
  defaulted: boolean;
  days: number;
  floor: number;
  max: number;
  spend_rollups_days: number;
  routing_decisions: {
    days: number;
    capped: boolean;          // true ONLY when the cap bites
    cap_days: number | null;  // null ⇔ uncapped (cap ≤ 0 — the tenant value governs alone)
  };
  operator: {
    usage_events_days: number;
    guardrail_compliance_days: number;
    guardrail_flag_days: number;
    guardrail_degraded_days: number;
  };
}

export const orgs = {
  // Slice 1a made GET /admin/organizations a paginated envelope ({items,…}). This client keeps its
  // Organization[] contract for the org-PICKERS that consume it (Connect keys, Budgets, Requests,
  // Analytics) by unwrapping the first page. size=100 is the picker's bound; a searchable picker for
  // 100+ orgs is a Slice-2/3 follow-up — but it never renders {items} as if it were an array again.
  list: () => api<{ items: Organization[] }>("/admin/organizations?size=100").then((p) => p.items),
  create: (name: string) =>
    api<Organization>("/admin/organizations", { method: "POST", body: { name } }),
  updateLimits: (orgId: string, limits: OrgLimits) =>
    api<Organization>(`/admin/organizations/${orgId}/limits`, { method: "PUT", body: limits }),
  retentionEffective: (orgId: string) =>
    api<RetentionEffective>(`/admin/organizations/${orgId}/retention/effective`),
  updateRetention: (orgId: string, retentionDays: number | null) =>
    api<Organization>(`/admin/organizations/${orgId}/retention`,
        { method: "PUT", body: { retention_days: retentionDays } }),
};
