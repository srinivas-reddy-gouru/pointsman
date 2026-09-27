import { api } from "@/lib/api";

/** A control-plane login (admin_accounts) - NOT a data-plane hierarchy user. */
export interface Account {
  id: string;
  username: string;
  role: string;
  enabled: boolean;
  org_id?: string | null;
}

export const accounts = {
  /** Operator-only read (403 for tenant roles) - callers must degrade honestly. */
  list: () => api<Account[]>("/admin/users"),
  update: (id: string, change: { enabled?: boolean; password?: string }) =>
    api<Account>(`/admin/users/${encodeURIComponent(id)}`, { method: "PATCH", body: change }),
};
