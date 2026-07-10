import { api } from "@/lib/api";

/**
 * Organizations client (thin — keys hang off an org). Used to resolve which org a key issues
 * under: a TENANT_ADMIN uses their own me.orgId; a global ADMIN (orgId=null) picks from this
 * list. GET /admin/organizations is ADMIN-only server-side.
 */
export interface Organization {
  id: string;
  name: string;
  max_budget: number | null;
  status: string;
  created_at: string;
}

export const orgs = {
  list: () => api<Organization[]>("/admin/organizations"),
  create: (name: string) =>
    api<Organization>("/admin/organizations", { method: "POST", body: { name } }),
};
